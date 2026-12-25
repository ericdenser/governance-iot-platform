package com.eric.bff.exception;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.client.ClientAuthorizationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

// A failed token refresh has one answer: 401 SESSION_EXPIRED, without internal details
class OAuth2ErrorHandlingTest {

    @Test
    void onlyOneAdviceHandlesClientAuthorizationErrors() throws Exception {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(ControllerAdvice.class));
        long handlers = 0;
        for (var bd : scanner.findCandidateComponents("com.eric.bff")) {
            handlers += Arrays.stream(Class.forName(bd.getBeanClassName()).getDeclaredMethods())
                    .map(m -> m.getAnnotation(ExceptionHandler.class))
                    .filter(a -> a != null && Arrays.asList(a.value()).contains(ClientAuthorizationException.class))
                    .count();
        }
        assertEquals(1, handlers);
    }

    @Test
    void unexpectedOAuth2ErrorDoesNotLeakItsMessage() {
        var request = new MockHttpServletRequest();
        request.getSession(true);
        var ex = new ClientAuthorizationException(new OAuth2Error("server_error", "keycloak internal detail xyz", null), "keycloak");
        var res = new GlobalExceptionHandler().handleOAuth2Reauth(ex, request);
        assertEquals(401, res.getStatusCode().value());
        assertEquals("SESSION_EXPIRED", res.getBody().get("code"));
        assertFalse(res.getBody().toString().contains("xyz"));
    }

    @RestController
    static class Expired {
        @GetMapping("/stream")
        void stream() {
            throw new ClientAuthorizationException(new OAuth2Error("invalid_grant"), "keycloak");
        }
    }

    // EventSource only accepts text/event-stream; the answer is still a 401, not a failure of the handler
    @Test
    void theLiveStreamAlsoGetsThe401() throws Exception {
        MockMvcBuilders.standaloneSetup(new Expired()).setControllerAdvice(new GlobalExceptionHandler()).build()
                .perform(get("/stream").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("SESSION_EXPIRED"));
    }
}
