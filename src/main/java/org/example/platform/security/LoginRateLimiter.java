package org.example.platform.security;

import java.time.Clock;
import java.util.Objects;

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

    private final LoginRateLimitStore store;
    private final int emailLimit;
    private final int ipLimit;
    private final long window;

    public LoginRateLimiter(Clock clock, int emailLimit, int ipLimit, long window) {
        this(new InMemoryLoginRateLimitStore(clock), emailLimit, ipLimit, window);
    }

    public LoginRateLimiter(LoginRateLimitStore store, int emailLimit, int ipLimit, long window) {
        if (emailLimit <= 0 || ipLimit <= 0 || window <= 0) {
            throw new IllegalArgumentException("Quota phải dương");
        }
        this.store = Objects.requireNonNull(store, "store must not be null");
        this.emailLimit = emailLimit;
        this.ipLimit = ipLimit;
        this.window = window;
    }

    public void email(String email) {
        store.take("email:" + email, emailLimit, window);
    }

    public void ip(String ip) {
        store.take("ip:" + ip, ipLimit, window);
    }
}
