package org.example.platform.security;

public final class PasswordHashingOverloadedException extends RuntimeException {
    private final long retryAfterSeconds;

    public PasswordHashingOverloadedException(long retryAfterSeconds) {
        super("AUTH_OVERLOADED");
        this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
    }

    public PasswordHashingOverloadedException(long retryAfterSeconds, Throwable cause) {
        super("AUTH_OVERLOADED", cause);
        this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
    }

    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
