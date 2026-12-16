package org.example.platform.checkout;

public final class CheckoutOverloadedException extends RuntimeException {
    public enum Reason {
        QUEUE_FULL("queue_full"),
        WAIT_TIMEOUT("wait_timeout"),
        INTERRUPTED("interrupted");

        private final String tag;

        Reason(String tag) {
            this.tag = tag;
        }

        public String tag() {
            return tag;
        }
    }

    private final long retryAfterSeconds;
    private final Reason reason;

    public CheckoutOverloadedException(long retryAfterSeconds, Reason reason) {
        super("CHECKOUT_OVERLOADED");
        this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
        this.reason = reason;
    }

    public CheckoutOverloadedException(long retryAfterSeconds, Reason reason, Throwable cause) {
        super("CHECKOUT_OVERLOADED", cause);
        this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
        this.reason = reason;
    }

    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }

    public Reason reason() {
        return reason;
    }
}
