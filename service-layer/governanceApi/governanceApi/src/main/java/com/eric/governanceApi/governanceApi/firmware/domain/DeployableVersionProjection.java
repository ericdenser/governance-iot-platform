package com.eric.governanceApi.governanceApi.firmware.domain;

import java.time.Instant;

import com.eric.governanceApi.governanceApi.device.domain.TargetChip;

public record DeployableVersionProjection(
    String versionId,
    String version,
    String firmwareId,
    String firmwareName,
    String ownerGroupId,      // pra SPA mostrar de qual grupo é
    FirmwareStatus status,
    Instant uploadedAt,
    TargetChip targetChip
) {}