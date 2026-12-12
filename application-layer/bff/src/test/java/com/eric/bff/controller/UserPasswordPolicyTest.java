package com.eric.bff.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;

import com.eric.bff.config.KeycloakAdminClient;

// Keycloak's password policy rejections reach the SPA as a readable message, not a raw 400
class UserPasswordPolicyTest {

    private static final String KEYCLOAK_BODY =
            "{\"error\":\"invalidPasswordMinLengthMessage\",\"error_description\":\"Invalid password: minimum length 10.\"}";

    private static HttpClientErrorException keycloak400(String body) {
        return HttpClientErrorException.create(HttpStatus.BAD_REQUEST, "Bad Request", HttpHeaders.EMPTY,
                body.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }

    private static UserController controllerThrowing(HttpClientErrorException ex) {
        KeycloakAdminClient kc = new KeycloakAdminClient() {
            @Override
            public void resetPassword(String userId, String newPassword, boolean temporary) {
                throw ex;
            }

            @Override
            public String createUser(Map<String, Object> representation) {
                throw ex;
            }
        };
        return new UserController(kc, null, null);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> error(ResponseEntity<?> res) {
        return (Map<String, Object>) ((Map<String, Object>) res.getBody()).get("error");
    }

    @Test
    void resetRejectedByPolicyAnswersWeakPassword() {
        var res = controllerThrowing(keycloak400(KEYCLOAK_BODY))
                .resetPassword("u1", new UserController.ResetPasswordRequest("abcdefghij", true));
        assertEquals(400, res.getStatusCode().value());
        assertEquals("WEAK_PASSWORD", error(res).get("code"));
    }

    @Test
    void createRejectedByPolicyAnswersWeakPassword() {
        var res = controllerThrowing(keycloak400(KEYCLOAK_BODY)).createUser(
                new UserController.CreateUserRequest("maria", null, null, null, true, false, "mariamaria1"));
        assertEquals(400, res.getStatusCode().value());
        assertEquals("WEAK_PASSWORD", error(res).get("code"));
    }

    @Test
    void shortPasswordIsRejectedBeforeKeycloakWithAMessage() {
        var res = controllerThrowing(keycloak400(KEYCLOAK_BODY))
                .resetPassword("u1", new UserController.ResetPasswordRequest("abc123", true));
        assertEquals(400, res.getStatusCode().value());
        assertEquals("VALIDATION_FAILED", error(res).get("code"));
    }

    @Test
    void otherKeycloak400sAreNotRelabelled() {
        var other = keycloak400("{\"errorMessage\":\"User exists with same username\"}");
        assertThrows(HttpClientErrorException.class, () -> controllerThrowing(other)
                .resetPassword("u1", new UserController.ResetPasswordRequest("abcdefghij", true)));
    }
}
