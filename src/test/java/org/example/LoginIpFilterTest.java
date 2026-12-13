package org.example;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.example.platform.security.ClientIpResolver;
import org.example.platform.security.LoginIpFilter;
import org.example.platform.security.LoginRateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.*;

class LoginIpFilterTest {
    @Test
    void countsMalformedBodiesBeforeControllerAndDoesNotTrustForwardedIp() throws Exception {
        var filter = new LoginIpFilter(new LoginRateLimiter(Clock.systemUTC(), 10, 100, 900), new ObjectMapper());
        var calls = new AtomicInteger();
        for (int i = 0; i < 101; i++) {
            var request = new MockHttpServletRequest("POST", "/api/auth/token");
            request.setServletPath("/api/auth/token");
            request.setRemoteAddr("127.0.0.9");
            request.addHeader("X-Forwarded-For", "192.0.2." + i);
            request.setContent("{bad".getBytes(StandardCharsets.UTF_8));
            var response = new MockHttpServletResponse();
            filter.doFilter(request, response, (r, s) -> calls.incrementAndGet());
            assertEquals(i < 100 ? 200 : 429, response.getStatus());
            if (i == 100) {
                assertTrue(Long.parseLong(response.getHeader("Retry-After")) > 0);
                assertEquals("no-store", response.getHeader("Cache-Control"));
            }
        }
        assertEquals(100, calls.get());
    }

    @Test
    void resolvesRealClientIpBehindTrustedProxyCidrAndIsolatesClients() throws Exception {
        var resolver = ClientIpResolver.fromCsv("10.0.0.0/8");
        var filter = new LoginIpFilter(new LoginRateLimiter(Clock.systemUTC(), 10, 3, 900), resolver, new ObjectMapper());

        for (int i = 0; i < 4; i++) {
            var req = loginRequest("10.0.1.5", "203.0.113.10");
            var res = new MockHttpServletResponse();
            filter.doFilter(req, res, (r, s) -> {});
            assertEquals(i < 3 ? 200 : 429, res.getStatus());
        }

        // Different client behind the exact same trusted load balancer keeps its own quota
        var otherClientReq = loginRequest("10.0.1.5", "203.0.113.20");
        var otherClientRes = new MockHttpServletResponse();
        filter.doFilter(otherClientReq, otherClientRes, (r, s) -> {});
        assertEquals(200, otherClientRes.getStatus());
    }

    @Test
    void walksMultiHopForwardedChainRightToLeftAndIgnoresSpoofedLeftEntries() throws Exception {
        var resolver = ClientIpResolver.fromCsv("10.0.0.0/8, 172.16.0.0/12");
        var filter = new LoginIpFilter(new LoginRateLimiter(Clock.systemUTC(), 10, 2, 900), resolver, new ObjectMapper());

        for (int i = 0; i < 3; i++) {
            // Attacker rotates leftmost spoofed IP, but real client IP before trusted edge proxy is 203.0.113.77
            var req = loginRequest("10.0.0.2", "198.51.100." + i + ", 203.0.113.77, 172.16.0.9");
            var res = new MockHttpServletResponse();
            filter.doFilter(req, res, (r, s) -> {});
            assertEquals(i < 2 ? 200 : 429, res.getStatus());
        }
    }

    @Test
    void ignoresForwardedHeaderWhenRemoteAddrIsNotInTrustedProxies() {
        var resolver = ClientIpResolver.fromCsv("10.0.0.0/8");
        var req = loginRequest("198.51.100.50", "203.0.113.99");
        assertEquals("198.51.100.50", resolver.resolve(req));
    }

    @Test
    void supportsIpv6TrustedProxyAndFallsBackSafelyOnMalformedForwardedHeader() {
        var resolver = ClientIpResolver.fromCsv("::1, 10.0.0.0/8");

        var ipv6Req = loginRequest("::1", "2001:db8::42");
        assertEquals("2001:db8:0:0:0:0:0:42", resolver.resolve(ipv6Req));

        var malformedReq = loginRequest("10.0.0.1", "not-an-ip");
        assertEquals("10.0.0.1", resolver.resolve(malformedReq));

        var missingHeaderReq = loginRequest("10.0.0.1", null);
        assertEquals("10.0.0.1", resolver.resolve(missingHeaderReq));

        assertThrows(IllegalArgumentException.class, () -> ClientIpResolver.fromCsv("10.0.0.1/99"));
        assertThrows(IllegalArgumentException.class, () -> ClientIpResolver.fromCsv("not-an-ip"));
    }

    private static MockHttpServletRequest loginRequest(String remoteAddr, String xForwardedFor) {
        var request = new MockHttpServletRequest("POST", "/api/auth/token");
        request.setServletPath("/api/auth/token");
        request.setRemoteAddr(remoteAddr);
        if (xForwardedFor != null) {
            request.addHeader("X-Forwarded-For", xForwardedFor);
        }
        return request;
    }
}
