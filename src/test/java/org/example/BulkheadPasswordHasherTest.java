package org.example;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.example.platform.security.BCryptPasswordHasher;
import org.example.platform.security.BulkheadPasswordHasher;
import org.example.platform.security.PasswordHashingOverloadedException;
import org.example.service.PasswordHasher;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BulkheadPasswordHasherTest {

    @Test
    void enforcesSharedConcurrencyLimitAcrossHashAndMatchesWithoutQueue() throws Exception {
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        PasswordHasher blocking = new PasswordHasher() {
            @Override
            public String hash(String rawPassword) {
                entered.countDown();
                await(release);
                return "hashed:" + rawPassword;
            }

            @Override
            public boolean matches(String rawPassword, String passwordHash) {
                entered.countDown();
                await(release);
                return true;
            }
        };

        var bulkhead = new BulkheadPasswordHasher(blocking, 2, 0, 0, 1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Future<String> f1 = pool.submit(() -> bulkhead.hash("secret-1"));
            Future<Boolean> f2 = pool.submit(() -> bulkhead.matches("secret-2", "hash"));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertEquals(0, bulkhead.availablePermits());

            var exHash = assertThrows(PasswordHashingOverloadedException.class, () -> bulkhead.hash("secret-3"));
            assertEquals(1, exHash.retryAfterSeconds());
            var exMatch = assertThrows(PasswordHashingOverloadedException.class, () -> bulkhead.matches("secret-3", "hash"));
            assertEquals(1, exMatch.retryAfterSeconds());

            release.countDown();
            assertEquals("hashed:secret-1", f1.get(5, TimeUnit.SECONDS));
            assertTrue(f2.get(5, TimeUnit.SECONDS));
        }
        assertEquals(2, bulkhead.availablePermits());
        assertEquals(0, bulkhead.waitingCount());
    }

    @Test
    void alwaysReleasesPermitWhenDelegateThrowsException() {
        PasswordHasher failing = new PasswordHasher() {
            @Override
            public String hash(String rawPassword) {
                throw new IllegalArgumentException("boom-hash");
            }

            @Override
            public boolean matches(String rawPassword, String passwordHash) {
                throw new IllegalStateException("boom-matches");
            }
        };

        var bulkhead = new BulkheadPasswordHasher(failing, 1, 0, 0, 1);
        assertThrows(IllegalArgumentException.class, () -> bulkhead.hash("pw"));
        assertEquals(1, bulkhead.availablePermits());
        assertThrows(IllegalStateException.class, () -> bulkhead.matches("pw", "hash"));
        assertEquals(1, bulkhead.availablePermits());
    }

    @Test
    void boundedQueueAcceptsWithinLimitAndRejectsExcessAndTimeout() throws Exception {
        var holderEntered = new CountDownLatch(1);
        var holderRelease = new CountDownLatch(1);
        PasswordHasher controlled = new PasswordHasher() {
            @Override
            public String hash(String rawPassword) {
                if ("hold".equals(rawPassword)) {
                    holderEntered.countDown();
                    await(holderRelease);
                }
                return "ok:" + rawPassword;
            }

            @Override
            public boolean matches(String rawPassword, String passwordHash) {
                return true;
            }
        };

        var bulkhead = new BulkheadPasswordHasher(controlled, 1, 2, 500, 1);
        try (var pool = Executors.newFixedThreadPool(4)) {
            Future<String> holder = pool.submit(() -> bulkhead.hash("hold"));
            assertTrue(holderEntered.await(5, TimeUnit.SECONDS));

            Future<String> waiter1 = pool.submit(() -> bulkhead.hash("w1"));
            Future<String> waiter2 = pool.submit(() -> bulkhead.hash("w2"));
            waitUntil(() -> bulkhead.waitingCount() == 2);

            // Queue is full (2/2): 4th request fails fast immediately
            assertThrows(PasswordHashingOverloadedException.class, () -> bulkhead.hash("overflow"));

            holderRelease.countDown();
            assertEquals("ok:hold", holder.get(5, TimeUnit.SECONDS));
            assertEquals("ok:w1", waiter1.get(5, TimeUnit.SECONDS));
            assertEquals("ok:w2", waiter2.get(5, TimeUnit.SECONDS));
        }
        assertEquals(1, bulkhead.availablePermits());
        assertEquals(0, bulkhead.waitingCount());

        // Timeout case: waiter times out and frees its waiting slot
        var hold2Entered = new CountDownLatch(1);
        var hold2Release = new CountDownLatch(1);
        PasswordHasher slow = new PasswordHasher() {
            @Override
            public String hash(String rawPassword) {
                hold2Entered.countDown();
                await(hold2Release);
                return "done";
            }

            @Override
            public boolean matches(String rawPassword, String passwordHash) {
                return true;
            }
        };
        var shortTimeoutBulkhead = new BulkheadPasswordHasher(slow, 1, 1, 50, 2);
        try (var pool = Executors.newFixedThreadPool(1)) {
            Future<String> holder = pool.submit(() -> shortTimeoutBulkhead.hash("slow"));
            assertTrue(hold2Entered.await(5, TimeUnit.SECONDS));
            var ex = assertThrows(PasswordHashingOverloadedException.class, () -> shortTimeoutBulkhead.hash("timed-out"));
            assertEquals(2, ex.retryAfterSeconds());
            assertEquals(0, shortTimeoutBulkhead.waitingCount());
            hold2Release.countDown();
            holder.get(5, TimeUnit.SECONDS);
        }
        assertEquals(1, shortTimeoutBulkhead.availablePermits());
    }

    @Test
    void highConcurrencyNeverExceedsConfiguredMaxConcurrentForLevels1To3() throws Exception {
        for (int level : new int[]{1, 2, 3}) {
            var inFlight = new AtomicInteger();
            var maxObserved = new AtomicInteger();
            PasswordHasher tracked = new PasswordHasher() {
                @Override
                public String hash(String rawPassword) {
                    int now = inFlight.incrementAndGet();
                    maxObserved.accumulateAndGet(now, Math::max);
                    try {
                        Thread.sleep(20L);
                        return "h";
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    } finally {
                        inFlight.decrementAndGet();
                    }
                }

                @Override
                public boolean matches(String rawPassword, String passwordHash) {
                    hash(rawPassword);
                    return true;
                }
            };

            var bulkhead = new BulkheadPasswordHasher(tracked, level, 2, 30, 1);
            var succeeded = new AtomicInteger();
            var rejected = new AtomicInteger();
            try (var pool = Executors.newFixedThreadPool(12)) {
                var futures = new ArrayList<Future<?>>();
                for (int i = 0; i < 24; i++) {
                    int idx = i;
                    futures.add(pool.submit(() -> {
                        try {
                            if (idx % 2 == 0) bulkhead.hash("pw");
                            else bulkhead.matches("pw", "h");
                            succeeded.incrementAndGet();
                        } catch (PasswordHashingOverloadedException e) {
                            rejected.incrementAndGet();
                        }
                    }));
                }
                for (var f : futures) {
                    f.get(10, TimeUnit.SECONDS);
                }
            }
            assertTrue(maxObserved.get() >= 1 && maxObserved.get() <= level,
                    "level=" + level + " maxObserved=" + maxObserved.get());
            assertEquals(24, succeeded.get() + rejected.get());
            assertTrue(succeeded.get() >= level);
            assertEquals(level, bulkhead.availablePermits());
            assertEquals(0, bulkhead.waitingCount());
        }
    }

    @Test
    void worksWithRealBCryptKeepingDefaultCost10AndValidatesParameters() {
        var real = new BulkheadPasswordHasher(new BCryptPasswordHasher(), 2, 0, 0, 1);
        String hash = real.hash("ByteMeDemo!2026");
        assertTrue(hash.startsWith("$2a$10$"), "BCrypt default cost 10 must be preserved: " + hash);
        assertTrue(real.matches("ByteMeDemo!2026", hash));
        assertFalse(real.matches("WrongPassword", hash));
        assertEquals(2, real.availablePermits());

        assertThrows(IllegalArgumentException.class, () -> new BulkheadPasswordHasher(new BCryptPasswordHasher(), 0, 0, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new BulkheadPasswordHasher(new BCryptPasswordHasher(), 2, -1, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new BulkheadPasswordHasher(new BCryptPasswordHasher(), 2, 0, -1, 1));
        assertThrows(IllegalArgumentException.class, () -> new BulkheadPasswordHasher(new BCryptPasswordHasher(), 2, 0, 0, 0));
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
