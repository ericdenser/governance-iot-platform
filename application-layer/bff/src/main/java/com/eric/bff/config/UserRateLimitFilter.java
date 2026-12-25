package com.eric.bff.config;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

// Token bucket per user (per address when anonymous), so one session cannot flood the platform behind the BFF
public class UserRateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(UserRateLimitFilter.class);
    private static final int MAX_KEYS = 50_000;
    private static final long IDLE_NANOS = 10L * 60 * 1_000_000_000L;

    private final double perNano;
    private final int burst;
    private final LongSupplier nanoClock;
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    private static final class Bucket {
        double tokens;
        long last;

        Bucket(double tokens, long last) {
            this.tokens = tokens;
            this.last = last;
        }
    }

    public UserRateLimitFilter(double perSecond, int burst, LongSupplier nanoClock) {
        this.perNano = perSecond / 1_000_000_000d;
        this.burst = burst;
        this.nanoClock = nanoClock;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.startsWith("/realtime/") || path.startsWith("/actuator/health");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String key = keyOf(request);
        if (!take(key)) {
            log.warn("Pedidos demais, recusado: {} {} ({})", request.getMethod(), request.getRequestURI(), key);
            response.setStatus(429);
            response.setHeader("Retry-After", "1");
            response.setContentType("application/json");
            response.getWriter().write("{\"erro\":\"Muitas requisicoes. Aguarde um instante.\",\"code\":\"TOO_MANY_REQUESTS\"}");
            return;
        }
        chain.doFilter(request, response);
    }

    private static String keyOf(HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getName() != null && !"anonymousUser".equals(auth.getName())) {
            return "u:" + auth.getName();
        }
        return "ip:" + request.getRemoteAddr();
    }

    private boolean take(String key) {
        long now = nanoClock.getAsLong();
        if (buckets.size() > MAX_KEYS) buckets.values().removeIf(b -> now - b.last > IDLE_NANOS);
        Bucket b = buckets.computeIfAbsent(key, k -> new Bucket(burst, now));
        synchronized (b) {
            b.tokens = Math.min(burst, b.tokens + (now - b.last) * perNano);
            b.last = now;
            if (b.tokens < 1) return false;
            b.tokens -= 1;
            return true;
        }
    }
}
