package com.eric.governanceApi.governanceApi.firmware.dto;

import com.eric.governanceApi.governanceApi.shared.web.ValidationPatterns;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record SensorConfigDTO(
    @NotBlank
    @Pattern(regexp = ValidationPatterns.UUID_REGEX, message = "sensorId " + ValidationPatterns.UUID_MESSAGE)
    String sensorId
) {}
