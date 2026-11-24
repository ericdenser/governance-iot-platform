package com.eric.governanceApi.governanceApi.device.dto;

import com.eric.governanceApi.governanceApi.shared.web.ValidationPatterns;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class DeviceRegistrationRequest {

    @NotBlank
    @Pattern(regexp = ValidationPatterns.UUID_REGEX, message = "deviceId " + ValidationPatterns.UUID_MESSAGE)
    private String deviceId;

    @NotBlank @Size(max = 32)
    private String macAddress;

    @NotBlank
    @Pattern(regexp = ValidationPatterns.PROVISIONING_TOKEN_REGEX,
             message = "provisioningToken " + ValidationPatterns.PROVISIONING_TOKEN_MESSAGE)
    private String provisioningToken;

    @Size(max = 64)
    @Pattern(regexp = "^[\\p{Alnum} ._()+/-]*$", message = "hardwareModel tem caracteres inválidos")
    private String hardwareModel;
}
