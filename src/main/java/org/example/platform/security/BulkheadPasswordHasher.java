package org.example.platform.security;

import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.example.service.PasswordHasher;

public final class BulkheadPasswordHasher implements PasswordHasher {
    private final PasswordHasher delegate;
    private final Semaphore permits;
    private final int maxConcurrent;
    private final int maxWaiting;
    private final long acquireTimeoutMs;
    private final long retryAfterSeconds;
    private final AtomicInteger waiting = new AtomicInteger();

    public BulkheadPasswordHasher(
            PasswordHasher delegate,
            int maxConcurrent,
            int maxWaiting,
            long acquireTimeoutMs,
            long retryAfterSeconds) {
        this.delegate = Objects.requireNonNull(delegate, "delegate must not be null");
        if (maxConcurrent < 1) {
            throw new IllegalArgumentException("auth.password.bulkhead.max-concurrent must be >= 1");
        }
        if (maxWaiting < 0) {
            throw new IllegalArgumentException("auth.password.bulkhead.max-waiting must be >= 0");
        }
        if (acquireTimeoutMs < 0) {
            throw new IllegalArgumentException("auth.password.bulkhead.acquire-timeout-ms must be >= 0");
        }
        if (retryAfterSeconds < 1) {
            throw new IllegalArgumentException("auth.password.bulkhead.retry-after-seconds must be >= 1");
        }
        this.maxConcurrent = maxConcurrent;
        this.maxWaiting = maxWaiting;
        this.acquireTimeoutMs = acquireTimeoutMs;
        this.retryAfterSeconds = retryAfterSeconds;
        this.permits = new Semaphore(maxConcurrent, true);
    }

    @Override
    public String hash(String rawPassword) {
        acquirePermit();
        try {
            return delegate.hash(rawPassword);
        } finally {
            permits.release();
        }
    }

    @Override
    public boolean matches(String rawPassword, String passwordHash) {
        acquirePermit();
        try {
            return delegate.matches(rawPassword, passwordHash);
        } finally {
            permits.release();
        }
    }

    public int availablePermits() {
        return permits.availablePermits();
    }

    public int waitingCount() {
        return waiting.get();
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

    private void acquirePermit() {
        if (permits.tryAcquire()) {
            return;
        }
        if (maxWaiting == 0 || acquireTimeoutMs == 0) {
            throw new PasswordHashingOverloadedException(retryAfterSeconds);
        }
        if (!tryEnterWaitQueue()) {
            throw new PasswordHashingOverloadedException(retryAfterSeconds);
        }
        try {
            if (!permits.tryAcquire(acquireTimeoutMs, TimeUnit.MILLISECONDS)) {
                throw new PasswordHashingOverloadedException(retryAfterSeconds);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PasswordHashingOverloadedException(retryAfterSeconds, e);
        } finally {
            waiting.decrementAndGet();
        }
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
}
