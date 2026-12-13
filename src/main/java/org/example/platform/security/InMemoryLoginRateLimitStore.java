package org.example.platform.security;

import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

public final class InMemoryLoginRateLimitStore implements LoginRateLimitStore {
    private static final int MAX_BUCKETS = 100_000;

    private record Bucket(long start, int count) {}

    private final Map<String, Bucket> buckets = new HashMap<>();
    private final Clock clock;
    private long nextCleanup;

    public InMemoryLoginRateLimitStore(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public synchronized void take(String key, int limit, long windowSeconds) {
        long now = clock.instant().getEpochSecond();
        if (now >= nextCleanup) {
            buckets.entrySet().removeIf(e -> now >= e.getValue().start() + windowSeconds);
            nextCleanup = now + windowSeconds;
        }
        Bucket old = buckets.get(key);
        if (old != null && now >= old.start() + windowSeconds) {
            old = null;
        }
        if (old != null && old.count() >= limit) {
            throw new LoginRateLimiter.LimitExceeded(Math.max(1, old.start() + windowSeconds - now));
        }
        if (old == null && buckets.size() >= MAX_BUCKETS) {
            throw new LoginRateLimiter.LimitExceeded(windowSeconds);
        }
        buckets.put(key, old == null ? new Bucket(now, 1) : new Bucket(old.start(), old.count() + 1));
    }
}
