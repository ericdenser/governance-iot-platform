package com.eric.dataaccess.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.servlet.HandlerInterceptor;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

// One line per data query: who, which route, how many devices, which period, how many points, outcome and time
public class QueryAuditInterceptor implements HandlerInterceptor {

    public static final String DEVICES = "data_access.devices";
    public static final String POINTS = "data_access.points";
    private static final String STARTED = "data_access.started";
    private static final Logger log = LoggerFactory.getLogger("data_access.audit");

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
        req.setAttribute(STARTED, System.nanoTime());
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest req, HttpServletResponse res, Object handler, Exception ex) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        Object started = req.getAttribute(STARTED);
        long ms = started instanceof Long t ? (System.nanoTime() - t) / 1_000_000 : -1;
        log.info("data_access sub={} route={} devices={} from={} to={} points={} status={} ms={}",
                auth == null ? "-" : auth.getName(), req.getRequestURI(),
                value(req.getAttribute(DEVICES)), value(req.getParameter("from")), value(req.getParameter("to")),
                value(req.getAttribute(POINTS)), res.getStatus(), ms);
    }

    private static Object value(Object o) {
        return o == null ? "-" : o;
    }
}
