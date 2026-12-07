package com.eric.dataaccess.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.web.ErrorResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import com.eric.dataaccess.scope.NotFoundException;

@RestControllerAdvice
public class ErrorHandler {

    private static final Logger log = LoggerFactory.getLogger(ErrorHandler.class);

    @ExceptionHandler(NotFoundException.class)
    public ResponseEntity<ApiError> notFound(NotFoundException e) {
        return body(HttpStatus.NOT_FOUND, e.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiError> badRequest(IllegalArgumentException e) {
        return body(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ApiError> status(ResponseStatusException e) {
        HttpStatus s = HttpStatus.valueOf(e.getStatusCode().value());
        return body(s, e.getReason() == null ? s.getReasonPhrase() : e.getReason());
    }

    // The client hung up (usually a live stream): nothing can be written back and it is not a server fault
    @ExceptionHandler(org.springframework.web.context.request.async.AsyncRequestNotUsableException.class)
    public void clientGone(Exception e) {
        log.debug("client disconnected: {}", e.getMessage());
    }

    // Framework errors keep their status; Redis trouble is "try again"; anything else is a 500 with a body
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> other(Exception e) {
        if (e instanceof ErrorResponse er) {
            HttpStatus s = HttpStatus.valueOf(er.getStatusCode().value());
            return body(s, s.getReasonPhrase());
        }
        if (e instanceof DataAccessResourceFailureException || e instanceof QueryTimeoutException) {
            log.warn("Redis unavailable: {}", e.getMessage());
            return body(HttpStatus.SERVICE_UNAVAILABLE, "Serviço temporariamente indisponível, tente de novo em instantes");
        }
        log.error("Unhandled error", e);
        return body(HttpStatus.INTERNAL_SERVER_ERROR, "Erro interno");
    }

    public static String code(HttpStatus s) {
        return switch (s) {
            case NOT_FOUND -> "NOT_FOUND";
            case BAD_REQUEST -> "BAD_REQUEST";
            case TOO_MANY_REQUESTS -> "TOO_MANY_REQUESTS";
            case SERVICE_UNAVAILABLE -> "UNAVAILABLE";
            case INTERNAL_SERVER_ERROR -> "INTERNAL";
            default -> s.name();
        };
    }

    private static ResponseEntity<ApiError> body(HttpStatus s, String message) {
        // explicit type: a refused SSE request (Accept: text/event-stream) still gets the JSON error
        return ResponseEntity.status(s).contentType(org.springframework.http.MediaType.APPLICATION_JSON).body(new ApiError(code(s), message));
    }
}
