package org.example.platform.security;

@FunctionalInterface
public interface LoginRateLimitStore {
    void take(String key, int limit, long windowSeconds);
}
