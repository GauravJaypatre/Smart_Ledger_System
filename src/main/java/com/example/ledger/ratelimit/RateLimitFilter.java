package com.example.ledger.ratelimit;

import java.io.IOException;
import java.time.Duration;

import com.example.ledger.auth.AuthUser;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Fixed-window rate limit per user on money-moving POST endpoints, backed by Redis (INCR + EXPIRE).
 * Fails open: if Redis is unavailable, requests are allowed (the database still protects correctness).
 */
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    private final StringRedisTemplate redis;
    private final int perMinute;

    public RateLimitFilter(StringRedisTemplate redis, int perMinute) {
        this.redis = redis;
        this.perMinute = perMinute;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof AuthUser user && isLimited(request)) {
            String key = "ratelimit:" + user.userId() + ":" + (System.currentTimeMillis() / 60_000);
            try {
                Long count = redis.opsForValue().increment(key);
                if (count != null && count == 1L) {
                    redis.expire(key, Duration.ofSeconds(70));
                }
                if (count != null && count > perMinute) {
                    response.setStatus(429);
                    response.setHeader("Retry-After", "60");
                    response.setContentType("application/json");
                    response.getWriter().write("{\"code\":\"RATE_LIMITED\",\"message\":\"Too many requests, slow down\"}");
                    return;
                }
            } catch (RuntimeException e) {
                log.warn("Rate limiter unavailable, allowing request: {}", e.getMessage());
            }
        }
        chain.doFilter(request, response);
    }

    private boolean isLimited(HttpServletRequest request) {
        if (!"POST".equals(request.getMethod())) {
            return false;
        }
        String path = request.getRequestURI();
        return path.equals("/api/v1/transfers") || path.endsWith("/deposit");
    }
}
