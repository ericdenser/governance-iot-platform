package com.eric.governanceApi.governanceApi.hardware.dto;

import java.util.List;

import com.eric.governanceApi.governanceApi.hardware.domain.HardwareFamily;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

// Create (code required) or update (code ignored) a hardware profile; family fields are checked in the service
public record HardwareProfileRequest(
    @Pattern(regexp = "^[A-Z][A-Z0-9_]{1,31}$", message = "Código: letras maiúsculas, números e _, até 32") String code,
    @NotBlank @Size(max = 64) String label,
    @NotNull HardwareFamily family,
    @NotNull List<String> commands,
    Integer imageChipId,
    Integer elfMachine,
    Integer bootloaderOffset,
    Integer partitionTableOffset,
    Integer nvsOffset,
    Integer nvsSize,
    Integer otadataOffset,
    Integer appOffset,
    Integer fsOffset,
    boolean wifiInPackage,
    @NotNull @DecimalMin("20") @DecimalMax("150") Double tempHighC,
    boolean active
) {}
