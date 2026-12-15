package org.example.platform.security;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LoginRateLimiterConcurrencyTest {
    private static class TestClock extends Clock {
        final AtomicLong seconds = new AtomicLong(1_800_000_000);

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochSecond(seconds.get()); }
    }

    // Each worker starts together; failures in workers are propagated by Future.get.
    private static <T> List<T> concurrent(int workers, Callable<T> task) throws Exception {
        var ready = new CountDownLatch(workers);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(workers)) {
            var futures = new ArrayList<java.util.concurrent.Future<T>>();
            for (int i = 0; i < workers; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(10, TimeUnit.SECONDS));
                    return task.call();
                }));
            }
            try {
                assertTrue(ready.await(10, TimeUnit.SECONDS));
            } finally {
                start.countDown();
            }
            var results = new ArrayList<T>();
            for (var future : futures) results.add(future.get(20, TimeUnit.SECONDS));
            return results;
        }
    }

    private static boolean take(Runnable request) {
        try {
            request.run();
            return true;
        } catch (LoginRateLimiter.LimitExceeded e) {
            assertTrue(e.retryAfter() > 0);
            return false;
        }
    }

    @Test void sameAndManyKeysKeepExactQuotasDuringConcurrentCleanupAndWindowReset() throws Exception {
        var clock = new TestClock();
        var limiter = new LoginRateLimiter(clock, 7, 11, 10);
        // Includes colliding String hashes and the same value in the IP/email namespaces.
        var keys = List.of("Aa", "BB", "same", "other", "fifth", "sixth", "seventh", "eighth");
        for (int round = 0; round < 30; round++) {
            var counts = concurrent(16, () -> {
                var accepted = new int[keys.size() * 2];
                for (int attempt = 0; attempt < 16; attempt++) {
                    for (int k = 0; k < keys.size(); k++) {
                        String key = keys.get(k);
                        if (take(() -> limiter.email(key))) accepted[k]++;
                        if (take(() -> limiter.ip(key))) accepted[k + keys.size()]++;
                    }
                }
                return accepted;
            });
            for (int k = 0; k < keys.size() * 2; k++) {
                int index = k;
                assertEquals(k < keys.size() ? 7 : 11,
                        counts.stream().mapToInt(c -> c[index]).sum(), "round=" + round + ", key=" + k);
            }
            clock.seconds.addAndGet(10);
        }
    }

    @Test void simultaneousNewKeysRespectCapacityAndCleanupReturnsEverySlot() throws Exception {
        var clock = new TestClock();
        var limiter = new LoginRateLimiter(clock, 2, 2, 10, 65);
        var sequence = new AtomicInteger();
        for (int round = 0; round < 30; round++) {
            // Complete the scan first: admission can conservatively reject while slots are being reclaimed.
            limiter.ip("cleanup-trigger");
            var batches = concurrent(16, () -> {
                var accepted = new ArrayList<String>();
                for (int i = 0; i < 16; i++) {
                    String key = "new-" + sequence.getAndIncrement();
                    if (take(() -> limiter.email(key))) accepted.add(key);
                }
                return accepted;
            });
            var accepted = batches.stream().flatMap(List::stream).toList();
            assertEquals(64, accepted.size(), "round=" + round);
            // Capacity rejection must not evict live keys or prevent their remaining quota.
            for (String key : accepted) {
                limiter.email(key);
                assertThrows(LoginRateLimiter.LimitExceeded.class, () -> limiter.email(key));
            }
            assertEquals(10, assertThrows(LoginRateLimiter.LimitExceeded.class,
                    () -> limiter.ip("new-ip")).retryAfter());
            clock.seconds.addAndGet(10);
        }
    }

    @Test void cleanupPreservesLiveQuotasAndWindowStartsAtFirstRequest() {
        var clock = new TestClock();
        var limiter = new LoginRateLimiter(clock, 1, 1, 10, 4);
        limiter.email("expired-a");
        limiter.email("expired-b");
        clock.seconds.addAndGet(5);
        limiter.email("live-a");
        limiter.email("live-b");
        clock.seconds.addAndGet(5);
        limiter.email("new-a");
        limiter.email("new-b");
        assertEquals(5, assertThrows(LoginRateLimiter.LimitExceeded.class,
                () -> limiter.email("live-a")).retryAfter());
        assertThrows(LoginRateLimiter.LimitExceeded.class, () -> limiter.email("over-capacity"));
        clock.seconds.addAndGet(4);
        assertEquals(1, assertThrows(LoginRateLimiter.LimitExceeded.class,
                () -> limiter.email("live-a")).retryAfter());
        // Renewal works at capacity even before the next scheduled scan.
        clock.seconds.incrementAndGet();
        limiter.email("live-a");
        assertEquals(10, assertThrows(LoginRateLimiter.LimitExceeded.class,
                () -> limiter.email("live-a")).retryAfter());
    }

    @Test void defaultCapacityIsSharedByEmailAndIp() {
        var clock = new TestClock();
        var limiter = new LoginRateLimiter(clock, 2, 2, 10);
        for (int i = 0; i < 50_000; i++) {
            limiter.email("email-" + i);
            limiter.ip("ip-" + i);
        }
        assertThrows(LoginRateLimiter.LimitExceeded.class, () -> limiter.email("extra-email"));
        assertThrows(LoginRateLimiter.LimitExceeded.class, () -> limiter.ip("extra-ip"));
        limiter.email("email-0");
        clock.seconds.addAndGet(10);
        limiter.email("extra-email");
        limiter.ip("extra-ip");
    }

    @Test void updatingOneKeyDoesNotHoldAGlobalLock() throws Exception {
        var insideUpdate = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var clock = new TestClock() {
            final AtomicInteger reads = new AtomicInteger();

            @Override public Instant instant() {
                if (Thread.currentThread().getName().equals("paused-limiter") && reads.incrementAndGet() == 2) {
                    insideUpdate.countDown();
                    try {
                        assertTrue(resume.await(10, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                }
                return super.instant();
            }
        };
        var limiter = new LoginRateLimiter(clock, 10, 10, 900);
        limiter.email("hot");
        limiter.ip("independent");
        try (var paused = Executors.newSingleThreadExecutor(r -> new Thread(r, "paused-limiter"));
                var other = Executors.newSingleThreadExecutor()) {
            var hot = paused.submit(() -> limiter.email("hot"));
            try {
                assertTrue(insideUpdate.await(10, TimeUnit.SECONDS));
                other.submit(() -> limiter.ip("independent")).get(5, TimeUnit.SECONDS);
            } finally {
                resume.countDown();
            }
            hot.get(5, TimeUnit.SECONDS);
        }
    }
}
