package com.eric.dataaccess.web;

import java.io.IOException;
import java.time.Duration;
import java.util.Optional;

import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import com.eric.dataaccess.security.Caller;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

// Runs after authorization, so only accepted tokens count against a subject's limits
public class RateLimitFilter extends OncePerRequestFilter {

    private static final org.slf4j.Logger AUDIT = org.slf4j.LoggerFactory.getLogger("data_access.audit");

    private final QueryThrottle throttle;

    public RateLimitFilter(QueryThrottle throttle) {
        this.throttle = throttle;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        // live connections are limited by ConnectionLimiter, not per query
        return !uri.startsWith("/data/v1/") || uri.equals("/data/v1/stream") || uri.equals("/data/v1/ws");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) {
            chain.doFilter(req, res);
            return;
        }
        Caller caller = Caller.from(auth);
        Optional<Duration> refused = throttle.admit(caller);
        if (refused.isPresent()) {
            AUDIT.info("data_access sub={} route={} devices=- from=- to=- points=- status=429 ms=0", caller.sub(), req.getRequestURI());
            res.setStatus(429);
            res.setHeader("Retry-After", String.valueOf(Math.max(1, refused.get().toSeconds())));
            res.setContentType(MediaType.APPLICATION_JSON_VALUE);
            res.setCharacterEncoding("UTF-8");
            res.getWriter().write("{\"error\":\"TOO_MANY_REQUESTS\",\"message\":\"Muitas consultas; tente de novo em instantes\"}");
            return;
        }
        try {
            chain.doFilter(req, res);
        } finally {
            throttle.release(caller);
        }
    }
}
