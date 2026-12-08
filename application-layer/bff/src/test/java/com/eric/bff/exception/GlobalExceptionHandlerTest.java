package com.eric.bff.exception;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.web.servlet.resource.NoResourceFoundException;

// A path the BFF does not have is a 404, not an internal error
class GlobalExceptionHandlerTest {

    @Test
    void unknownRouteIs404() throws Exception {
        var handler = new GlobalExceptionHandler();
        var res = handler.handleNotFound(new NoResourceFoundException(HttpMethod.GET, "/provisioning/generate-package", null));
        assertEquals(404, res.getStatusCode().value());
        assertEquals("NOT_FOUND", res.getBody().get("code"));
    }
}
