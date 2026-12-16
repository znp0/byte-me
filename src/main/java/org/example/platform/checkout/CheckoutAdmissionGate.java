package org.example.platform.checkout;

import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.example.common.CheckoutOverloadedException;
import org.example.common.CheckoutOverloadedException.Reason;

public final class CheckoutAdmissionGate {
    private final boolean enabled;
    private final Semaphore permits;
    private final int maxConcurrent;
    private final int maxWaiting;
    private final long acquireTimeoutMs;
    private final long retryAfterSeconds;
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger waiting = new AtomicInteger();
    private final Timer waitTimer;
    private final Counter admittedCounter;
    private final Counter rejectedQueueFull;
    private final Counter rejectedWaitTimeout;
    private final Counter rejectedInterrupted;

    private CheckoutAdmissionGate(
            boolean enabled,
            int maxConcurrent,
            int maxWaiting,
            long acquireTimeoutMs,
            long retryAfterSeconds,
            MeterRegistry registry) {
        this.enabled = enabled;
        this.maxConcurrent = maxConcurrent;
        this.maxWaiting = maxWaiting;
        this.acquireTimeoutMs = acquireTimeoutMs;
        this.retryAfterSeconds = retryAfterSeconds;
        this.permits = enabled ? new Semaphore(maxConcurrent, true) : null;

        MeterRegistry metrics = registry != null ? registry : new SimpleMeterRegistry();
        this.waitTimer = Timer.builder("checkout.admission.wait")
                .description("Time spent waiting in the bounded checkout admission queue")
                .register(metrics);
        this.admittedCounter = Counter.builder("checkout.admission.admitted")
                .description("Checkout requests admitted to execute their transaction")
                .register(metrics);
        this.rejectedQueueFull = rejectedCounter(metrics, Reason.QUEUE_FULL);
        this.rejectedWaitTimeout = rejectedCounter(metrics, Reason.WAIT_TIMEOUT);
        this.rejectedInterrupted = rejectedCounter(metrics, Reason.INTERRUPTED);
        Gauge.builder("checkout.admission.in_flight", inFlight, AtomicInteger::get)
                .description("Currently executing checkouts inside the admission gate")
                .register(metrics);
        Gauge.builder("checkout.admission.waiting", waiting, AtomicInteger::get)
                .description("Currently queued checkout requests waiting for admission")
                .register(metrics);
    }

    public static CheckoutAdmissionGate disabled() {
        return disabled(null);
    }

    public static CheckoutAdmissionGate disabled(MeterRegistry registry) {
        return new CheckoutAdmissionGate(false, 0, 0, 0L, 1L, registry);
    }

    public CheckoutAdmissionGate(
            int maxConcurrent,
            int maxWaiting,
            long acquireTimeoutMs,
            long retryAfterSeconds,
            MeterRegistry registry) {
        this(true,
                requireAtLeast(maxConcurrent, 1, "order.checkout.admission.max-concurrent"),
                requireAtLeast(maxWaiting, 0, "order.checkout.admission.max-waiting"),
                requireAtLeast(acquireTimeoutMs, 0L, "order.checkout.admission.acquire-timeout-ms"),
                requireAtLeast(retryAfterSeconds, 1L, "order.checkout.admission.retry-after-seconds"),
                registry);
    }

    public <T> T execute(Supplier<T> action) {
        Objects.requireNonNull(action, "action must not be null");
        if (!enabled) {
            inFlight.incrementAndGet();
            try {
                return action.get();
            } finally {
                inFlight.decrementAndGet();
            }
        }
        acquirePermit();
        inFlight.incrementAndGet();
        try {
            return action.get();
        } finally {
            inFlight.decrementAndGet();
            permits.release();
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public int maxConcurrent() {
        return maxConcurrent;
    }

    public int maxWaiting() {
        return maxWaiting;
    }

    public long acquireTimeoutMs() {
        return acquireTimeoutMs;
    }

    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }

    public int availablePermits() {
        return enabled ? permits.availablePermits() : Integer.MAX_VALUE;
    }

    public int inFlightCount() {
        return inFlight.get();
    }

    public int waitingCount() {
        return waiting.get();
    }

    private void acquirePermit() {
        if (permits.tryAcquire()) {
            waitTimer.record(0L, TimeUnit.NANOSECONDS);
            admittedCounter.increment();
            return;
        }
        if (maxWaiting == 0 || acquireTimeoutMs == 0 || !tryEnterWaitQueue()) {
            waitTimer.record(0L, TimeUnit.NANOSECONDS);
            rejectedQueueFull.increment();
            throw new CheckoutOverloadedException(retryAfterSeconds, Reason.QUEUE_FULL);
        }
        long startNs = System.nanoTime();
        boolean acquired = false;
        try {
            acquired = permits.tryAcquire(acquireTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            rejectedInterrupted.increment();
            throw new CheckoutOverloadedException(retryAfterSeconds, Reason.INTERRUPTED, e);
        } finally {
            waiting.decrementAndGet();
            waitTimer.record(System.nanoTime() - startNs, TimeUnit.NANOSECONDS);
        }
        if (!acquired) {
            rejectedWaitTimeout.increment();
            throw new CheckoutOverloadedException(retryAfterSeconds, Reason.WAIT_TIMEOUT);
        }
        admittedCounter.increment();
    }

    private boolean tryEnterWaitQueue() {
        while (true) {
            int current = waiting.get();
            if (current >= maxWaiting) {
                return false;
            }
            if (waiting.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    private static Counter rejectedCounter(MeterRegistry metrics, Reason reason) {
        return Counter.builder("checkout.admission.rejected")
                .description("Checkout requests rejected by the admission gate")
                .tag("reason", reason.tag())
                .register(metrics);
    }

    private static int requireAtLeast(int value, int min, String name) {
        if (value < min) {
            throw new IllegalArgumentException(name + " must be >= " + min);
        }
        return value;
    }

    private static long requireAtLeast(long value, long min, String name) {
        if (value < min) {
            throw new IllegalArgumentException(name + " must be >= " + min);
        }
        return value;
    }
}
