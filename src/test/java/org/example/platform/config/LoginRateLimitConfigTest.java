package org.example.platform.config;

import java.time.Clock;

import org.example.platform.security.InMemoryLoginRateLimitStore;
import org.example.platform.security.RedisLoginRateLimitStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LoginRateLimitConfigTest {
    private final AdapterConfiguration config = new AdapterConfiguration();

    @Test
    void selectsInMemoryStoreByDefault() {
        @SuppressWarnings("unchecked")
        ObjectProvider<StringRedisTemplate> emptyProvider = mock(ObjectProvider.class);
        var store = config.loginRateLimitStore(Clock.systemUTC(), "memory", "byteme:login:rl", emptyProvider);
        assertInstanceOf(InMemoryLoginRateLimitStore.class, store);
        verifyNoInteractions(emptyProvider);
    }

    @Test
    void selectsRedisStoreWhenConfiguredAndFailsFastWithoutTemplate() {
        @SuppressWarnings("unchecked")
        ObjectProvider<StringRedisTemplate> presentProvider = mock(ObjectProvider.class);
        when(presentProvider.getIfAvailable()).thenReturn(mock(StringRedisTemplate.class));
        var store = config.loginRateLimitStore(Clock.systemUTC(), "redis", "byteme:login:rl", presentProvider);
        assertInstanceOf(RedisLoginRateLimitStore.class, store);

        @SuppressWarnings("unchecked")
        ObjectProvider<StringRedisTemplate> emptyProvider = mock(ObjectProvider.class);
        when(emptyProvider.getIfAvailable()).thenReturn(null);
        assertThrows(IllegalStateException.class,
                () -> config.loginRateLimitStore(Clock.systemUTC(), "redis", "byteme:login:rl", emptyProvider));
    }

    @Test
    void rejectsUnsupportedStoreTypeAndWiresTrustedProxies() {
        @SuppressWarnings("unchecked")
        ObjectProvider<StringRedisTemplate> emptyProvider = mock(ObjectProvider.class);
        assertThrows(IllegalArgumentException.class,
                () -> config.loginRateLimitStore(Clock.systemUTC(), "memcached", "byteme:login:rl", emptyProvider));

        var resolver = config.clientIpResolver("10.0.0.0/8");
        var req = new MockHttpServletRequest();
        req.setRemoteAddr("10.0.0.2");
        req.addHeader("X-Forwarded-For", "203.0.113.55");
        assertEquals("203.0.113.55", resolver.resolve(req));
    }
}
