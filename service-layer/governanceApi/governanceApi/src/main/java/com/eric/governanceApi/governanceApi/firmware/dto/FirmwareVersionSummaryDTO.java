package com.eric.governanceApi.governanceApi.firmware.dto;

import java.time.Instant;

import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareStatus;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;

public record FirmwareVersionSummaryDTO(
    String versionId,
    String version,
    FirmwareStatus status,
    Instant uploadedAt,
    String createdByUsername,
    int deployCount,
    long sizeBytes,
    boolean deepSleepEnabled,
    Integer deepSleepIntervalS,
    String releaseNotes
) {
    public static FirmwareVersionSummaryDTO from(FirmwareVersion v) {
        return new FirmwareVersionSummaryDTO(
            v.getFirmwareVersionId(),
            v.getVersion(),
            v.getStatus(),
            v.getUploadedAt(),
            v.getCreatedByUsername(),
            v.getDeployCount(),
            v.getSizeBytes(),
            v.isDeepSleepEnabled(),
            v.getDeepSleepIntervalS(),
            v.getReleaseNotes()
        );
    }
}
