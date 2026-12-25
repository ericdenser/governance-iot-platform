package com.eric.bff.exception;

import java.util.regex.Pattern;
import java.util.regex.Matcher;
import org.slf4j.event.Level;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.oauth2.client.ClientAuthorizationException;
import org.springframework.security.oauth2.client.ClientAuthorizationRequiredException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MultipartException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;

import java.util.Map;

@ControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger logger = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private static final Pattern MESSAGE = Pattern.compile("\"(?:message|errorMessage)\"\\s*:\\s*\"([^\"]{1,300})\"");

    // Only the reason, not the whole answer
    private static String reason(String body) {
        Matcher m = MESSAGE.matcher(body);
        return m.find() ? m.group(1) : "sem detalhe";
    }

    @ExceptionHandler(RestClientResponseException.class)
    public ResponseEntity<String> handleUpstreamError(RestClientResponseException ex) {
        logger.atLevel(ex.getStatusCode().is5xxServerError() ? Level.WARN : Level.INFO)
            .log("O serviço chamado respondeu {}: {}", ex.getStatusCode().value(), reason(ex.getResponseBodyAsString()));
        return ResponseEntity
                .status(ex.getStatusCode())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ex.getResponseBodyAsString());
    }

    @ExceptionHandler(ResourceAccessException.class)
    public ResponseEntity<Map<String, String>> handleConnectionError(ResourceAccessException ex) {
        logger.error("Serviço chamado fora do ar: {}", ex.getMessage());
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
        logger.info("Sessão encerrada, o Keycloak não renovou o token: {}", ex.getMessage());
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        // Explicit type: the live stream accepts only text/event-stream and would turn this answer into a 500
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("erro", "Sessao expirada. Faca login novamente.",
                             "code", "SESSION_EXPIRED"));
    }

    // Route that does not exist in the BFF: 404 instead of falling into the generic 500
    @ExceptionHandler(org.springframework.web.servlet.resource.NoResourceFoundException.class)
    public ResponseEntity<Map<String, String>> handleNotFound(org.springframework.web.servlet.resource.NoResourceFoundException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Map.of("erro", "Recurso nao encontrado.", "code", "NOT_FOUND"));
    }

    // Unreadable body, parameter of the wrong type or an upload that is not multipart: the caller's mistake
    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class, MultipartException.class})
    public ResponseEntity<Map<String, String>> handleInvalidInput(Exception ex) {
        logger.info("Pedido inválido: {}", ex.getMessage());
        return refused(ex instanceof ErrorResponse er ? er.getStatusCode() : HttpStatus.BAD_REQUEST, HttpHeaders.EMPTY);
    }

    private static ResponseEntity<Map<String, String>> refused(HttpStatusCode status, HttpHeaders headers) {
        Map<String, String> body = switch (status.value()) {
            case 404 -> Map.of("erro", "Recurso nao encontrado.", "code", "NOT_FOUND");
            case 405 -> Map.of("erro", "Metodo nao permitido nesta rota.", "code", "METHOD_NOT_ALLOWED");
            case 413 -> Map.of("erro", "Arquivo maior que o permitido.", "code", "INVALID_REQUEST");
            case 415 -> Map.of("erro", "Tipo de conteudo nao aceito nesta rota.", "code", "UNSUPPORTED_MEDIA_TYPE");
            default -> Map.of("erro", "Requisicao invalida: confira os parametros enviados.", "code", "INVALID_REQUEST");
        };
        return ResponseEntity.status(status).headers(headers).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> handleGenericError(Exception ex) {
        // Spring already knows the status of a mistake in the request (missing parameter, wrong method or content type)
        if (ex instanceof ErrorResponse er && er.getStatusCode().is4xxClientError()) {
            logger.info("Pedido recusado: {}", ex.getMessage());
            return refused(er.getStatusCode(), er.getHeaders());
        }
        logger.error("Erro não tratado", ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("erro", "Erro interno. Tente novamente."));
    }
}
