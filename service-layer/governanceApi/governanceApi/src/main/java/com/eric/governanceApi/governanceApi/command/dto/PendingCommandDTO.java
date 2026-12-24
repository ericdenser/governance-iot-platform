package com.eric.governanceApi.governanceApi.command.dto;

// The command a device is executing. remainingS is counted here, so the browser clock does not matter
public record PendingCommandDTO(String command, long timeoutS, long remainingS) {}
