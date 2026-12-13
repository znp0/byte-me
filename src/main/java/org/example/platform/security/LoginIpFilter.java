package org.example.platform.security;

import java.io.IOException;
import java.util.Objects;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.example.common.ApiError;
import org.springframework.web.filter.OncePerRequestFilter;

public final class LoginIpFilter extends OncePerRequestFilter {
    private final LoginRateLimiter limiter;
    private final ClientIpResolver ipResolver;
    private final ObjectMapper json;

    public LoginIpFilter(LoginRateLimiter limiter, ObjectMapper json) {
        this(limiter, ClientIpResolver.trustNone(), json);
    }

    public LoginIpFilter(LoginRateLimiter limiter, ClientIpResolver ipResolver, ObjectMapper json) {
        this.limiter = Objects.requireNonNull(limiter, "limiter must not be null");
        this.ipResolver = Objects.requireNonNull(ipResolver, "ipResolver must not be null");
        this.json = Objects.requireNonNull(json, "json must not be null");
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest r) {
        return !r.getMethod().equals("POST") || !r.getServletPath().equals("/api/auth/token");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest r, HttpServletResponse s, FilterChain chain)
            throws ServletException, IOException {
        try {
            limiter.ip(ipResolver.resolve(r));
        } catch (LoginRateLimiter.LimitExceeded e) {
            s.setStatus(429);
            s.setContentType("application/json");
            s.setHeader("Retry-After", Long.toString(e.retryAfter()));
            s.setHeader("Cache-Control", "no-store");
            json.writeValue(s.getOutputStream(),
                    new ApiError(429, "LOGIN_RATE_LIMITED", "Vượt giới hạn đăng nhập.", r.getRequestURI()));
            return;
        }
        chain.doFilter(r, s);
    }
}
