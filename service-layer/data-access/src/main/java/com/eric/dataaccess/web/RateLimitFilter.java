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

    private final QueryThrottle throttle;

    public RateLimitFilter(QueryThrottle throttle) {
        this.throttle = throttle;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/data/v1/");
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
