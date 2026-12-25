package com.eric.governanceApi.governanceApi.shared.web;

import lombok.extern.slf4j.Slf4j;
import java.time.Instant;
import java.util.Map;

import com.eric.governanceApi.governanceApi.shared.exception.ErrorCode;

import lombok.Builder;
import lombok.Data;

@Slf4j
@Data
@Builder
public class ApiResponse<T> {
    private boolean success;
    private T data;
    private ApiError error;
    private Instant timestamp;
    private String traceId;
    private String path;


    public static <T> ApiResponse<T> success(T data, String path) {
        return ApiResponse.<T>builder()
            .success(true)
            .data(data)
            .error(null)
            .timestamp(Instant.now())
            .traceId(RequestTrace.current())
            .path(path)
            .build();
    }

    public static <T> ApiResponse<T> error(String code, String message, String path) {
        return errorInternal(new ApiError(code, message, null), path);
    }

    public static <T> ApiResponse<T> error(ErrorCode code, String message, String path) {
        return errorInternal(new ApiError(code.name(), message, null), path);
    }

    public static <T> ApiResponse<T> error(ErrorCode code, String message, Map<String, String> fieldErrors, String path) {
        return errorInternal(new ApiError(code.name(), message, fieldErrors), path);
    }

    private static <T> ApiResponse<T> errorInternal(ApiError error, String path) {
        // the only place every refusal goes through: the log says why, not just the status
        log.info("Resposta de erro {}: {}{}", error.getCode(), error.getMessage(), error.getFieldErrors() != null ? " " + error.getFieldErrors() : "");
        return ApiResponse.<T>builder()
            .success(false)
            .data(null)
            .error(error)
            .timestamp(Instant.now())
            .traceId(RequestTrace.current())
            .path(path)
            .build();
    }
}
