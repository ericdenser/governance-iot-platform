package com.eric.bff.exception;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.client.ClientAuthorizationException;
import org.springframework.security.oauth2.client.ClientAuthorizationRequiredException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;

import java.util.Map;

@ControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger logger = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(RestClientResponseException.class)
    public ResponseEntity<String> handleUpstreamError(RestClientResponseException ex) {
        logger.warn("Upstream {} em {}", ex.getStatusCode().value(), ex.getMessage());
        return ResponseEntity
                .status(ex.getStatusCode())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ex.getResponseBodyAsString());
    }

    @ExceptionHandler(ResourceAccessException.class)
    public ResponseEntity<Map<String, String>> handleConnectionError(ResourceAccessException ex) {
        logger.warn("Upstream indisponivel: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(Map.of("erro", "Servico temporariamente indisponivel."));
    }

    /**
     * Refresh token expirado/invalidado no Keycloak — a session ainda existe
     * no Redis mas o AuthorizedClient não consegue mais renovar o access token.
     * Traduz pra 401 pra o SPA (interceptor axios detecta e redireciona pra login).
     * Sem esse handler, cai no genérico e vira 500 (SPA mostra "Erro interno").
     *
     * Invalida a session aqui: sem isso ela continua autenticada no Redis e
     * TODO request seguinte (inclusive /me na tela de login) repete esse 401,
     * o que prendia o SPA num loop de reload em /?expired=1. Com a session
     * morta, /me volta a responder 200 authenticated=false.
     */
    @ExceptionHandler({ClientAuthorizationException.class, ClientAuthorizationRequiredException.class})
    public ResponseEntity<Map<String, String>> handleOAuth2Reauth(Exception ex, HttpServletRequest request) {
        logger.info("OAuth2 reauth needed: {} - {}", ex.getClass().getSimpleName(), ex.getMessage());
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(Map.of("erro", "Sessao expirada. Faca login novamente.",
                             "code", "SESSION_EXPIRED"));
    }

    // Route that does not exist in the BFF: 404 instead of falling into the generic 500
    @ExceptionHandler(org.springframework.web.servlet.resource.NoResourceFoundException.class)
    public ResponseEntity<Map<String, String>> handleNotFound(org.springframework.web.servlet.resource.NoResourceFoundException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Map.of("erro", "Recurso nao encontrado.", "code", "NOT_FOUND"));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> handleGenericError(Exception ex) {
        logger.error("Erro inesperado no BFF: {} - {}", ex.getClass().getSimpleName(), ex.getMessage());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("erro", "Erro interno. Tente novamente."));
    }
}
