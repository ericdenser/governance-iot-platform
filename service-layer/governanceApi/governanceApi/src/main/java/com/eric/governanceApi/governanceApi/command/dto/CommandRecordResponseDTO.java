package com.eric.governanceApi.governanceApi.command.dto;

import java.time.Instant;

import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.command.domain.CommandStatus;
import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;

public record CommandRecordResponseDTO(
    String commandId,
    DeviceCommands commandType,
    CommandStatus status,
    Instant sentAt,
    Instant completedAt,
    String errorMessage,
    String deviceId,
    String deviceName,
    String createdByActorId,
    String createdByUsername
) {

    public static CommandRecordResponseDTO from(CommandRecord command) {
        return new CommandRecordResponseDTO(
            command.getCommandId(),
            command.getCommandType(),
            command.getStatus(),
            command.getSentAt(),
            command.getCompletedAt(),
            command.getErrorMessage(),
            command.getTargetDevice() != null ? command.getTargetDevice().getDeviceId() : null,
            command.getTargetDevice() != null ? command.getTargetDevice().getName() : null,
            command.getCreatedByActorId(),
            command.getCreatedByUsername()
        );
    }
}
