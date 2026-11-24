package com.eric.governanceApi.governanceApi.firmware.dto;

import com.eric.governanceApi.governanceApi.shared.web.ValidationPatterns;

import java.util.List;

import com.eric.governanceApi.governanceApi.device.domain.TargetChip;

import jakarta.annotation.Nullable;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;


public record CreateFirmwareRequestDTO (
    @NotBlank @Size(max = 50)
    String firmwareName,

    @Size(max = 500)
    String description,

    @NotBlank @Size(max = 30)
    String initialVersion,

    boolean isProvisioning,

    @Nullable
    @Pattern(regexp = ValidationPatterns.UUID_REGEX, message = "ownerGroupId " + ValidationPatterns.UUID_MESSAGE)
    String ownerGroupId,

    boolean deepSleepEnabled,

    @Nullable @Min(30)
    Integer deepSleepIntervalS,

    @Valid
    List<SensorConfigDTO> sensors,

    // null = ESP32_S3
    @Nullable
    TargetChip targetChip){
}
