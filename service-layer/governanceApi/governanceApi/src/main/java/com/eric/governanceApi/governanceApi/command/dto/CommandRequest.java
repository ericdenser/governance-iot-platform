package com.eric.governanceApi.governanceApi.command.dto;

import com.eric.governanceApi.governanceApi.shared.web.ValidationPatterns;

import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.util.List;
import java.util.Map;

/**
 DTO para comandos.

 Exemplos:
    REBOOT:     { "command": "REBOOT",     "targetDevices": ["5125GQB:..."], "params": {"delay_ms": 3000} }
    DEEP_SLEEP: { "command": "DEEP_SLEEP", "targetDevices": ["A415fQ:..."], "params": {"duration_s": 3600} }
*/
public record CommandRequest(

    @NotNull(message = "command is required")
    DeviceCommands command,

    @NotEmpty(message = "targetDevices must contain at least one device id")
    List<@Pattern(regexp = ValidationPatterns.UUID_REGEX,
                  message = "targetDevices " + ValidationPatterns.UUID_MESSAGE) String> targetDevices,

    Map<String, Object> params  // nullable — REBOOT pode não ter params

) {}
