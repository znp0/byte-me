package org.example.platform.security;

import java.util.List;
import java.util.Objects;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

public final class RedisLoginRateLimitStore implements LoginRateLimitStore {
    public static final String DEFAULT_KEY_PREFIX = "byteme:login:rl";

    private static final DefaultRedisScript<List> FIXED_WINDOW_SCRIPT = createScript();

    private final StringRedisTemplate redis;
    private final String keyPrefix;

    public RedisLoginRateLimitStore(StringRedisTemplate redis) {
        this(redis, DEFAULT_KEY_PREFIX);
    }

    public RedisLoginRateLimitStore(StringRedisTemplate redis, String keyPrefix) {
        this.redis = Objects.requireNonNull(redis, "redis must not be null");
        String normalized = keyPrefix == null ? "" : keyPrefix.trim();
        while (normalized.endsWith(":")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("auth.login.key-prefix must not be blank");
        }
        this.keyPrefix = normalized;
    }

    @Override
    public void take(String key, int limit, long windowSeconds) {
        String redisKey = keyPrefix + ":" + key;
        @SuppressWarnings("unchecked")
        List<Long> result = (List<Long>) redis.execute(
                FIXED_WINDOW_SCRIPT,
                List.of(redisKey),
                Integer.toString(limit),
                Long.toString(windowSeconds));
        if (result == null || result.size() < 2 || result.get(0) == null || result.get(1) == null) {
            throw new IllegalStateException("Unexpected Redis rate-limit response");
        }
        if (result.get(0) == 0L) {
            throw new LoginRateLimiter.LimitExceeded(Math.max(1L, result.get(1)));
        }
    }

    private static DefaultRedisScript<List> createScript() {
        var script = new DefaultRedisScript<List>();
        script.setResultType(List.class);
        script.setScriptText("""
                local key = KEYS[1]
                local limit = tonumber(ARGV[1])
                local window = tonumber(ARGV[2])
                local current = tonumber(redis.call('GET', key) or '0')
                if current >= limit then
                    local ttl = redis.call('TTL', key)
                    if ttl < 0 then
                        redis.call('EXPIRE', key, window)
                        ttl = window
                    end
                    return {0, math.max(1, ttl)}
                end
                current = redis.call('INCR', key)
                local ttl = redis.call('TTL', key)
                if current == 1 or ttl < 0 then
                    redis.call('EXPIRE', key, window)
                    ttl = window
                end
                return {1, math.max(1, ttl)}
                """);
        return script;
    }
}
