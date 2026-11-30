package com.eric.governanceApi.governanceApi.firmware.domain;

import java.time.Instant;


public record DeployableVersionProjection(
    String versionId,
    String version,
    String firmwareId,
    String firmwareName,
    String ownerGroupId,      // pra SPA mostrar de qual grupo é
    FirmwareStatus status,
    Instant uploadedAt,
    String targetChip
) {}