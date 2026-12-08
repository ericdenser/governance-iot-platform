package com.eric.bff.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

// Each user gets a burst of 40 requests refilled at 20/s; past that the BFF answers 429 instead of loading the platform
class UserRateLimitFilterTest {

    private final AtomicLong nanos = new AtomicLong(1_000_000_000L);
    private final UserRateLimitFilter filter = new UserRateLimitFilter(20, 40, nanos::get);

    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    private int call(String user, String path) throws Exception {
        SecurityContextHolder.getContext().setAuthentication(user == null ? null : new TestingAuthenticationToken(user, null, "ROLE_USER"));
        MockHttpServletRequest req = new MockHttpServletRequest("GET", path);
        req.setRemoteAddr("10.0.0.9");
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilter(req, res, new MockFilterChain());
        return res.getStatus();
    }

    private int okCount(String user, String path, int n) throws Exception {
        int ok = 0;
        for (int i = 0; i < n; i++) if (call(user, path) == 200) ok++;
        return ok;
    }

    @Test
    void aBurstAboveTheLimitGets429AndTheBudgetRefills() throws Exception {
        assertEquals(40, okCount("ana", "/devices", 50));
        assertEquals(429, call("ana", "/devices"));
        nanos.addAndGet(1_000_000_000L);
        assertEquals(20, okCount("ana", "/devices", 30));
    }

    @Test
    void usersHaveSeparateBudgets() throws Exception {
        assertEquals(40, okCount("ana", "/devices", 45));
        assertEquals(40, okCount("bob", "/devices", 45));
    }

    @Test
    void anonymousCallersAreLimitedByAddress() throws Exception {
        assertEquals(40, okCount(null, "/me", 45));
    }

    @Test
    void liveStreamAndHealthAreNotCounted() throws Exception {
        assertEquals(100, okCount("ana", "/realtime/stream", 100));
        assertEquals(100, okCount("ana", "/actuator/health/liveness", 100));
        assertEquals(40, okCount("ana", "/devices", 45));
    }
}
