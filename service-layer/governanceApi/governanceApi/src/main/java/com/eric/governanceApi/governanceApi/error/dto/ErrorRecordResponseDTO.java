package com.eric.governanceApi.governanceApi.error.dto;

import java.time.Instant;

import com.eric.governanceApi.governanceApi.error.domain.DeviceError;
import com.eric.governanceApi.governanceApi.error.domain.ErrorStatus;
import com.eric.governanceApi.governanceApi.error.domain.ErrorRecord;

public record ErrorRecordResponseDTO(
    String errorId,
    String deviceId,
    String deviceName,
    DeviceError error,
    ErrorStatus status,
    Instant reportedAt,
    String message,
    String details,
    Instant fixedAt
) {
    public static ErrorRecordResponseDTO from(ErrorRecord e) {
        return new ErrorRecordResponseDTO(
            e.getErrorId(),
            e.getDevice() != null ? e.getDevice().getDeviceId() : null,
            e.getDevice() != null ? e.getDevice().getName() : null,
            e.getError(),
            e.getStatus(),
            e.getReportedAt(),
            e.getMessage(),
            e.getDetails(),
            e.getFixedAt()
        );
    }
}
