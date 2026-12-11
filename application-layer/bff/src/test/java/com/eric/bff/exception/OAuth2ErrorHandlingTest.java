package com.eric.bff.exception;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.client.ClientAuthorizationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;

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
}
