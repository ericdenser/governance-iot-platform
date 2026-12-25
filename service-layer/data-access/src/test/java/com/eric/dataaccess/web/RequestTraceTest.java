package com.eric.dataaccess.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;

@ExtendWith(OutputCaptureExtension.class)
class RequestTraceTest {

    private final RequestTrace filter = new RequestTrace();
    private final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/devices");
    private final MockHttpServletResponse response = new MockHttpServletResponse();
    private final AtomicReference<String> inside = new AtomicReference<>();
    private final Logger http = (Logger) LoggerFactory.getLogger("http");
    private final Level before = http.getLevel();

    // The service keeps this logger at WARN, and that outlives a context started by another test
    @BeforeEach
    void showTheLine() {
        http.setLevel(Level.INFO);
    }

    @AfterEach
    void restoreTheLevel() {
        http.setLevel(before);
    }

    @Test
    void theIdReceivedFollowsTheRequestAndGoesBackInTheAnswer(CapturedOutput out) throws Exception {
        request.addHeader("X-Request-Id", "a1b2c3d4e5f6");
        request.setQueryString("code=secret");
        filter.doFilter(request, response, (q, s) -> {
            inside.set(RequestTrace.current());
            ((MockHttpServletResponse) s).setStatus(404);
        });
        assertEquals("a1b2c3d4e5f6", inside.get());
        assertEquals("a1b2c3d4e5f6", response.getHeader("X-Request-Id"));
        assertTrue(out.getOut().contains("GET /devices 404 "), out.getOut());
        assertFalse(out.getOut().contains("secret"), "no query string in the log");
        assertNull(MDC.get("trace"), "nothing left for the next request on this thread");
    }

    @Test
    void anIdThatCouldForgeTextIsReplaced() throws Exception {
        request.addHeader("X-Request-Id", "abcdefgh\n2026 INFO forged");
        filter.doFilter(request, response, (q, s) -> inside.set(RequestTrace.current()));
        assertTrue(inside.get().matches("[0-9a-f]{12}"), inside.get());
        assertNotEquals(RequestTrace.newId(), RequestTrace.newId());
    }

    @Test
    void anExceptionIsLoggedAs500(CapturedOutput out) {
        assertThrows(IllegalStateException.class, () -> filter.doFilter(request, response, (q, s) -> {
            throw new IllegalStateException("bug");
        }));
        assertTrue(out.getOut().contains("GET /devices 500 "), out.getOut());
        assertNull(MDC.get("trace"));
    }

    @Test
    void healthchecksStayOutOfTheLog(CapturedOutput out) throws Exception {
        request.setRequestURI("/actuator/health/readiness");
        filter.doFilter(request, response, (q, s) -> { });
        assertFalse(out.getOut().contains("/actuator/health"), out.getOut());
    }
}
