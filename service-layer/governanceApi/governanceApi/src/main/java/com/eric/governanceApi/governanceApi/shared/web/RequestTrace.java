package com.eric.governanceApi.governanceApi.shared.web;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

// Same id for a request in every service (X-Request-Id), in all its log lines, plus one line with how it ended
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestTrace extends OncePerRequestFilter {

    public static final String HEADER = "X-Request-Id";
    public static final String KEY = "trace";

    private static final Logger HTTP = LoggerFactory.getLogger("http");
    // Anything else could forge text in the log
    private static final Pattern VALID = Pattern.compile("[A-Za-z0-9-]{8,64}");

    public static String newId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    // Id of the work in progress on this thread
    public static String current() {
        String id = MDC.get(KEY);
        return id != null ? id : newId();
    }

    // Healthchecks run every few seconds and say nothing about usage
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return request.getRequestURI().equals("/livez") || request.getRequestURI().startsWith("/actuator/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String received = request.getHeader(HEADER);
        String id = received != null && VALID.matcher(received).matches() ? received : newId();
        MDC.put(KEY, id);
        response.setHeader(HEADER, id);
        long start = System.nanoTime();
        boolean finished = false;
        try {
            chain.doFilter(request, response);
            finished = true;
        } finally {
            int status = finished ? response.getStatus() : 500;
            long ms = (System.nanoTime() - start) / 1_000_000;
            // never the query string: the login callback carries a code in it
            HTTP.atLevel(status >= 500 ? org.slf4j.event.Level.WARN : org.slf4j.event.Level.INFO)
                    .log("{} {} {} {}ms", request.getMethod(), request.getRequestURI(), status, ms);
            MDC.clear();
        }
    }
}
