package com.eric.governanceApi.governanceApi.device.dto;

import com.eric.governanceApi.governanceApi.shared.web.ValidationPatterns;


import jakarta.annotation.Nullable;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record GenerateFlashPackageRequest(
    @NotBlank @Size(max = 30)
    @Pattern(regexp = NO_CONTROL_CHARS, message = "deviceName não pode ter quebra de linha nem caracteres de controle")
    String deviceName,

    // Wi-Fi limits: SSID up to 32 bytes, WPA passphrase up to 64; no control chars (they would add lines to NVS / prov.txt)
    @Size(max = 32)
    @Pattern(regexp = NO_CONTROL_CHARS, message = "wifiSsid não pode ter quebra de linha nem caracteres de controle")
    String wifiSsid,
    @Size(max = 64)
    @Pattern(regexp = NO_CONTROL_CHARS, message = "wifiPass não pode ter quebra de linha nem caracteres de controle")
    String wifiPass,

    @Nullable
    @Pattern(regexp = ValidationPatterns.UUID_REGEX, message = "groupId " + ValidationPatterns.UUID_MESSAGE)
    String groupId,

    // null = ESP32_S3
    @Nullable
    String chip,

    // Optional backup network, kept by ESP-IDF boards only
    @Nullable @Size(max = 32)
    @Pattern(regexp = NO_CONTROL_CHARS, message = "wifiSsid2 não pode ter quebra de linha nem caracteres de controle")
    String wifiSsid2,
    @Nullable @Size(max = 64)
    @Pattern(regexp = NO_CONTROL_CHARS, message = "wifiPass2 não pode ter quebra de linha nem caracteres de controle")
    String wifiPass2
) {
    static final String NO_CONTROL_CHARS = "^[^\\p{Cntrl}]*$";
}
