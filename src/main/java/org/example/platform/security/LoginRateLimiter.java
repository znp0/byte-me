package org.example.platform.security;

import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class LoginRateLimiter {
    public static final class LimitExceeded extends RuntimeException {
        private final long retry;

        public LimitExceeded(long retry) {
            super("LOGIN_RATE_LIMITED");
            this.retry = retry;
        }

        public long retryAfter() {
            return retry;
        }
    }

    private record Bucket(long start, int count) {}

    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();
    // Includes slots reserved by in-flight insertions, so concurrent new keys cannot exceed the cap.
    private final AtomicInteger bucketCount = new AtomicInteger();
    private final AtomicLong nextCleanup = new AtomicLong();
    private final Clock clock;
    private final int emailLimit, ipLimit;
    private final long window;
    private final int maxBuckets;

    public LoginRateLimiter(Clock clock, int emailLimit, int ipLimit, long window) {
        this(clock, emailLimit, ipLimit, window, 100000);
    }

    LoginRateLimiter(Clock clock, int emailLimit, int ipLimit, long window, int maxBuckets) {
        if (emailLimit <= 0 || ipLimit <= 0 || window <= 0 || maxBuckets <= 0)
            throw new IllegalArgumentException("Quota phải dương");
        this.clock = clock;
        this.emailLimit = emailLimit;
        this.ipLimit = ipLimit;
        this.window = window;
        this.maxBuckets = maxBuckets;
    }

    public void email(String email) {
        take("email:" + email, emailLimit);
    }

    public void ip(String ip) {
        take("ip:" + ip, ipLimit);
    }

    private void take(String key, int limit) {
        long now = clock.instant().getEpochSecond();
        long cleanupAt = nextCleanup.get();
        if (now >= cleanupAt && nextCleanup.compareAndSet(cleanupAt, now + window)) {
            buckets.forEach((k, bucket) -> {
                // Conditional removal cannot delete a bucket renewed or incremented by another request.
                if (now >= bucket.start() + window && buckets.remove(k, bucket)) bucketCount.decrementAndGet();
            });
        }
        // compute serializes only updates to this key (or a colliding hash bin), including window reset.
        buckets.compute(key, (k, old) -> {
            long current = clock.instant().getEpochSecond();
            if (old == null) {
                var fresh = new Bucket(current, 1);
                reserveBucket();
                return fresh;
            }
            if (current >= old.start() + window) return new Bucket(current, 1);
            if (old.count() >= limit) throw new LimitExceeded(Math.max(1, old.start() + window - current));
            return new Bucket(old.start(), old.count() + 1);
        });
    }

    private void reserveBucket() {
        while (true) {
            int count = bucketCount.get();
            if (count >= maxBuckets) throw new LimitExceeded(window);
            if (bucketCount.compareAndSet(count, count + 1)) return;
        }
    }
}
