package com.eric.governanceApi.governanceApi.firmware.domain;

import java.time.Instant;


public record FirmwareListProjection(

    String firmwareId,
    String firmwareName,
    String description,
    String ownerGroupId,
    boolean provisioningFirmware,
    String targetChip,
    Instant createdAt,
    String createdByActorId,
    String createdByUsername,
    Long versionsCount,

    // Campos da última versão — podem vir null se o firmware não tem versão
    String latestVersionId,
    String latestVersionString,
    FirmwareStatus latestStatus,
    Instant latestUploadedAt,
    String latestCreatedByUsername,
    Integer latestDeployCount,
    Long latestSizeBytes,
    Boolean latestDeepSleepEnabled,
    Integer latestDeepSleepIntervalS
) {

}
