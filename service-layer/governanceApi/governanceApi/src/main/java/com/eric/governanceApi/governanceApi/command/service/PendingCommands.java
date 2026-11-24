package com.eric.governanceApi.governanceApi.command.service;

import java.util.Optional;

import org.springframework.stereotype.Component;

import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.command.domain.CommandStatus;
import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.command.repository.CommandRecordRepository;

// The command a device is executing, for the modules that hear the device answer
@Component
public class PendingCommands {

    private final CommandRecordRepository repository;

    public PendingCommands(CommandRecordRepository repository) {
        this.repository = repository;
    }

    public Optional<CommandRecord> of(String deviceId) {
        return repository.findFirstByTargetDevice_DeviceIdAndStatus(deviceId, CommandStatus.PENDING);
    }

    public Optional<CommandRecord> updateOf(String deviceId) {
        return repository.findFirstByTargetDevice_DeviceIdAndStatusAndCommandType(
            deviceId, CommandStatus.PENDING, DeviceCommands.UPDATE);
    }
}
