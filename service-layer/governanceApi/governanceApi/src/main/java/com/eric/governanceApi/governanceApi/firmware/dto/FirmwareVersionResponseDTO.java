package com.eric.governanceApi.governanceApi.firmware.dto;

import java.time.Instant;
import java.util.List;

import com.eric.governanceApi.governanceApi.device.domain.TargetChip;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareStatus;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;

public record FirmwareVersionResponseDTO (
    String versionId,
    String firmwareId,
    String firmwareName,
    String ownerGroupId,           // herdado do product — pra SPA mostrar badge de grupo
    boolean provisioningFirmware,  // herdado do product — pra SPA mostrar badge "Provisioning"
    TargetChip targetChip,         // herdado do product
    String version,
    String filename,
    String originalFilename,
    String sha256,
    long sizeBytes,
    String releaseNotes,
    FirmwareStatus status,
    List<FirmwareSensorConfigResponseDTO> sensorConfigs,
    Instant uploadedAt,
    int deployCount,
    String createdByActorId,
    String createdByUsername,
    boolean deepSleepEnabled,
    Integer deepSleepIntervalS
) {

    public static FirmwareVersionResponseDTO from(FirmwareVersion v) {

        List<FirmwareSensorConfigResponseDTO> sensors =
            v.getSensorConfigs().stream()
                .map(cfg -> new FirmwareSensorConfigResponseDTO(
                    cfg.getSensor().getCode(),
                    cfg.getSensor().getName(),
                    cfg.getPinMap(),
                    cfg.getMetricList()
                ))
                .toList();

        return new FirmwareVersionResponseDTO(
            v.getFirmwareVersionId(),
            v.getFirmware().getFirmwareId(),
            v.getFirmware().getFirmwareName(),
            v.getFirmware().getOwnerGroupId(),
            v.getFirmware().isProvisioningFirmware(),
            v.getFirmware().getTargetChip(),
            v.getVersion(),
            v.getFilename(),
            v.getOriginalFilename(),
            v.getSha256(),
            v.getSizeBytes(),
            v.getReleaseNotes(),
            v.getStatus(),
            sensors,
            v.getUploadedAt(),
            v.getDeployCount(),
            v.getCreatedByActorId(),
            v.getCreatedByUsername(),
            v.isDeepSleepEnabled(),
            v.getDeepSleepIntervalS());
    }

}
