package org.example;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.example.platform.checkout.CheckoutAdmissionGate;
import org.example.platform.checkout.CheckoutOverloadedException;
import org.example.platform.checkout.CheckoutOverloadedException.Reason;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CheckoutAdmissionGateTest {

    @Test
    void enforcesMaxConcurrentPermitsAndRecordsQueueWaitInBoundedQueue() throws Exception {
        var registry = new SimpleMeterRegistry();
        var gate = new CheckoutAdmissionGate(2, 1, 500, 1, registry);
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);

        try (var pool = Executors.newFixedThreadPool(3)) {
            Future<String> f1 = pool.submit(() -> gate.execute(() -> {
                entered.countDown();
                await(release);
                return "ok-1";
            }));
            Future<String> f2 = pool.submit(() -> gate.execute(() -> {
                entered.countDown();
                await(release);
                return "ok-2";
            }));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertEquals(0, gate.availablePermits());
            assertEquals(2, gate.inFlightCount());

            Future<String> queued = pool.submit(() -> gate.execute(() -> "ok-queued"));
            waitUntil(() -> gate.waitingCount() == 1);

            var rejected = assertThrows(CheckoutOverloadedException.class, () -> gate.execute(() -> "overflow"));
            assertEquals(Reason.QUEUE_FULL, rejected.reason());
            assertEquals(1, rejected.retryAfterSeconds());

            Thread.sleep(25L);
            release.countDown();
            assertEquals("ok-1", f1.get(5, TimeUnit.SECONDS));
            assertEquals("ok-2", f2.get(5, TimeUnit.SECONDS));
            assertEquals("ok-queued", queued.get(5, TimeUnit.SECONDS));
        }

        assertEquals(2, gate.availablePermits());
        assertEquals(0, gate.inFlightCount());
        assertEquals(0, gate.waitingCount());

        var waitTimer = registry.get("checkout.admission.wait").timer();
        assertEquals(4L, waitTimer.count());
        assertTrue(waitTimer.totalTime(TimeUnit.MILLISECONDS) > 0.0);
        assertEquals(3.0, registry.get("checkout.admission.admitted").counter().count());
        assertEquals(1.0, registry.get("checkout.admission.rejected").tag("reason", "queue_full").counter().count());
    }

    @Test
    void rejectsWaiterOnAcquireTimeoutAndRestoresWaitingCount() throws Exception {
        var registry = new SimpleMeterRegistry();
        var gate = new CheckoutAdmissionGate(1, 1, 40, 2, registry);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        try (var pool = Executors.newFixedThreadPool(1)) {
            Future<String> holder = pool.submit(() -> gate.execute(() -> {
                entered.countDown();
                await(release);
                return "held";
            }));
            assertTrue(entered.await(5, TimeUnit.SECONDS));

            var timedOut = assertThrows(CheckoutOverloadedException.class, () -> gate.execute(() -> "late"));
            assertEquals(Reason.WAIT_TIMEOUT, timedOut.reason());
            assertEquals(2, timedOut.retryAfterSeconds());
            assertEquals(0, gate.waitingCount());
            assertEquals(1, gate.inFlightCount());

            release.countDown();
            assertEquals("held", holder.get(5, TimeUnit.SECONDS));
        }

        assertEquals(1, gate.availablePermits());
        assertEquals(1.0, registry.get("checkout.admission.rejected").tag("reason", "wait_timeout").counter().count());
    }

    @Test
    void noQueueModeFailsFastWhenSaturated() throws Exception {
        var gate = new CheckoutAdmissionGate(1, 0, 0, 1, new SimpleMeterRegistry());
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        try (var pool = Executors.newFixedThreadPool(1)) {
            Future<String> holder = pool.submit(() -> gate.execute(() -> {
                entered.countDown();
                await(release);
                return "held";
            }));
            assertTrue(entered.await(5, TimeUnit.SECONDS));

            var rejected = assertThrows(CheckoutOverloadedException.class, () -> gate.execute(() -> "fast-fail"));
            assertEquals(Reason.QUEUE_FULL, rejected.reason());

            release.countDown();
            holder.get(5, TimeUnit.SECONDS);
        }
        assertEquals(1, gate.availablePermits());
    }

    @Test
    void alwaysReleasesPermitOnExceptionAndSupportsDisabledModeAndValidatesArgs() throws Exception {
        var gate = new CheckoutAdmissionGate(1, 1, 100, 1, new SimpleMeterRegistry());
        assertThrows(IllegalStateException.class, () -> gate.execute(() -> {
            throw new IllegalStateException("boom");
        }));
        assertEquals(1, gate.availablePermits());
        assertEquals(0, gate.inFlightCount());
        assertEquals(0, gate.waitingCount());

        var disabled = CheckoutAdmissionGate.disabled();
        assertFalse(disabled.isEnabled());
        var concurrency = new AtomicInteger();
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Future<Integer> f1 = pool.submit(() -> disabled.execute(() -> {
                entered.countDown();
                concurrency.incrementAndGet();
                await(release);
                return 1;
            }));
            Future<Integer> f2 = pool.submit(() -> disabled.execute(() -> {
                entered.countDown();
                concurrency.incrementAndGet();
                await(release);
                return 2;
            }));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            release.countDown();
            f1.get(5, TimeUnit.SECONDS);
            f2.get(5, TimeUnit.SECONDS);
        }
        assertEquals(2, concurrency.get());
        assertEquals(0, disabled.inFlightCount());

        assertThrows(IllegalArgumentException.class, () -> new CheckoutAdmissionGate(0, 1, 10, 1, null));
        assertThrows(IllegalArgumentException.class, () -> new CheckoutAdmissionGate(1, -1, 10, 1, null));
        assertThrows(IllegalArgumentException.class, () -> new CheckoutAdmissionGate(1, 0, -1, 1, null));
        assertThrows(IllegalArgumentException.class, () -> new CheckoutAdmissionGate(1, 0, 0, 0, null));
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Latch timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Condition did not become true within 5s");
            }
            Thread.sleep(5L);
        }
    }
}
