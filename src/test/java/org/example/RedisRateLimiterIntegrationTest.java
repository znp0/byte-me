package org.example;

import java.time.Clock;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.example.platform.security.ClientIpResolver;
import org.example.platform.security.LoginIpFilter;
import org.example.platform.security.LoginRateLimiter;
import org.example.platform.security.RedisLoginRateLimitStore;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class RedisRateLimiterIntegrationTest {
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379);

    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate redisTemplate;

    @BeforeAll
    static void setUpRedis() {
        var config = new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379));
        connectionFactory = new LettuceConnectionFactory(config);
        connectionFactory.afterPropertiesSet();
        redisTemplate = new StringRedisTemplate(connectionFactory);
        redisTemplate.afterPropertiesSet();
    }

    @AfterAll
    static void tearDownRedis() {
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    @Test
    void enforcesSingleGlobalQuotaAcrossMultipleReplicas() {
        String prefix = "test:multi:" + UUID.randomUUID();
        var replicaA = new LoginRateLimiter(new RedisLoginRateLimitStore(redisTemplate, prefix), 10, 5, 60);
        var replicaB = new LoginRateLimiter(new RedisLoginRateLimitStore(redisTemplate, prefix), 10, 5, 60);

        for (int i = 0; i < 6; i++) {
            replicaA.email("shared@example.test");
        }
        for (int i = 0; i < 4; i++) {
            replicaB.email("shared@example.test");
        }

        var exceededA = assertThrows(LoginRateLimiter.LimitExceeded.class, () -> replicaA.email("shared@example.test"));
        assertTrue(exceededA.retryAfter() >= 1 && exceededA.retryAfter() <= 60);
        assertThrows(LoginRateLimiter.LimitExceeded.class, () -> replicaB.email("shared@example.test"));

        // Different email remains unaffected
        replicaB.email("other@example.test");

        // Shared IP quota across replicas
        for (int i = 0; i < 3; i++) {
            replicaA.ip("203.0.113.10");
        }
        for (int i = 0; i < 2; i++) {
            replicaB.ip("203.0.113.10");
        }
        assertThrows(LoginRateLimiter.LimitExceeded.class, () -> replicaA.ip("203.0.113.10"));
    }

    @Test
    void countersSurviveBackendRestart() {
        String prefix = "test:restart:" + UUID.randomUUID();
        var beforeRestart = new LoginRateLimiter(new RedisLoginRateLimitStore(redisTemplate, prefix), 3, 10, 60);
        beforeRestart.email("restart@example.test");
        beforeRestart.email("restart@example.test");
        beforeRestart.email("restart@example.test");

        // Simulate a newly started backend instance with fresh in-process state
        var afterRestart = new LoginRateLimiter(new RedisLoginRateLimitStore(redisTemplate, prefix), 3, 10, 60);
        var exceeded = assertThrows(LoginRateLimiter.LimitExceeded.class, () -> afterRestart.email("restart@example.test"));
        assertTrue(exceeded.retryAfter() >= 1 && exceeded.retryAfter() <= 60);
    }

    @Test
    void windowExpiresAndResetsQuotaInRedis() throws Exception {
        String prefix = "test:ttl:" + UUID.randomUUID();
        var limiter = new LoginRateLimiter(new RedisLoginRateLimitStore(redisTemplate, prefix), 2, 10, 2);

        limiter.email("ttl@example.test");
        limiter.email("ttl@example.test");
        var exceeded = assertThrows(LoginRateLimiter.LimitExceeded.class, () -> limiter.email("ttl@example.test"));
        assertTrue(exceeded.retryAfter() >= 1 && exceeded.retryAfter() <= 2);

        Thread.sleep(2300L);
        assertDoesNotThrow(() -> limiter.email("ttl@example.test"));
    }

    @Test
    void concurrentRequestsAcrossReplicasCannotOverrunQuota() throws Exception {
        String prefix = "test:race:" + UUID.randomUUID();
        var replicaA = new LoginRateLimiter(new RedisLoginRateLimitStore(redisTemplate, prefix), 10, 100, 60);
        var replicaB = new LoginRateLimiter(new RedisLoginRateLimitStore(redisTemplate, prefix), 10, 100, 60);
        var accepted = new AtomicInteger();

        try (var pool = Executors.newFixedThreadPool(8)) {
            var futures = new ArrayList<Future<?>>();
            for (int i = 0; i < 40; i++) {
                var target = (i % 2 == 0) ? replicaA : replicaB;
                futures.add(pool.submit(() -> {
                    try {
                        target.email("concurrent@example.test");
                        accepted.incrementAndGet();
                    } catch (LoginRateLimiter.LimitExceeded ignored) {
                    }
                }));
            }
            for (var f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        }
        assertEquals(10, accepted.get());
    }

    @Test
    void loginIpFilterEnforcesSharedRedisQuotaBehindTrustedProxyAcrossReplicas() throws Exception {
        String prefix = "test:filter:" + UUID.randomUUID();
        var resolver = ClientIpResolver.fromCsv("10.0.0.0/8");
        var mapper = new ObjectMapper();
        var filterReplicaA = new LoginIpFilter(
                new LoginRateLimiter(new RedisLoginRateLimitStore(redisTemplate, prefix), 10, 3, 60),
                resolver, mapper);
        var filterReplicaB = new LoginIpFilter(
                new LoginRateLimiter(new RedisLoginRateLimitStore(redisTemplate, prefix), 10, 3, 60),
                resolver, mapper);

        for (int i = 0; i < 4; i++) {
            var req = new MockHttpServletRequest("POST", "/api/auth/token");
            req.setServletPath("/api/auth/token");
            req.setRemoteAddr("10.0.1.5");
            req.addHeader("X-Forwarded-For", "198.51.100.88");
            var res = new MockHttpServletResponse();
            var filter = (i < 2) ? filterReplicaA : filterReplicaB;
            filter.doFilter(req, res, (r, s) -> {});
            assertEquals(i < 3 ? 200 : 429, res.getStatus());
            if (i == 3) {
                assertTrue(Long.parseLong(res.getHeader("Retry-After")) >= 1);
                assertEquals("no-store", res.getHeader("Cache-Control"));
                assertTrue(res.getContentAsString().contains("LOGIN_RATE_LIMITED"));
            }
        }

        // Verify local in-memory fallback constructor still works cleanly
        var localLimiter = new LoginRateLimiter(Clock.systemUTC(), 1, 1, 60);
        localLimiter.email("local@example.test");
        assertThrows(LoginRateLimiter.LimitExceeded.class, () -> localLimiter.email("local@example.test"));
    }
}
