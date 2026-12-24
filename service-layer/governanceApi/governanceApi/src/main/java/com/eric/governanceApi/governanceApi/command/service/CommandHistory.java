package com.eric.governanceApi.governanceApi.command.service;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Component;

import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.command.domain.CommandStatus;
import com.eric.governanceApi.governanceApi.command.dto.CommandRecordResponseDTO;
import com.eric.governanceApi.governanceApi.command.dto.PendingCommandDTO;
import com.eric.governanceApi.governanceApi.command.repository.CommandBatchRepository;
import com.eric.governanceApi.governanceApi.command.repository.CommandRecordRepository;

// Commands a device received, for the device module
@Component
public class CommandHistory {

    private final CommandRecordRepository records;
    private final CommandBatchRepository batches;
    private final CommandTimeouts timeouts;

    public CommandHistory(CommandRecordRepository records, CommandBatchRepository batches, CommandTimeouts timeouts) {
        this.records = records;
        this.batches = batches;
        this.timeouts = timeouts;
    }

    // What each device is executing now, by device id; devices with nothing pending are left out
    public Map<String, PendingCommandDTO> pendingOf(Collection<String> deviceIds) {
        if (deviceIds.isEmpty()) return Map.of();
        Instant now = Instant.now();
        Map<String, PendingCommandDTO> pending = new HashMap<>();
        for (CommandRecord record : records.findByDevicesAndStatus(deviceIds, CommandStatus.PENDING)) {
            Instant deadline = timeouts.deadlineOf(record);
            if (deadline == null) continue;
            long remainingS = Math.max(0, Duration.between(now, deadline).toSeconds());
            pending.put(record.getTargetDevice().getDeviceId(),
                new PendingCommandDTO(record.getCommandType().name(), timeouts.secondsFor(record), remainingS));
        }
        return pending;
    }

    public Page<CommandRecordResponseDTO> of(String deviceId, Pageable pageable) {
        return records.findByTargetDevice_DeviceId(deviceId, pageable).map(CommandRecordResponseDTO::from);
    }

    // Returns how many batches were left empty and removed
    public int deleteOf(Long deviceDbId) {
        records.deleteByDeviceId(deviceDbId);
        return batches.deleteOrphanedBatches();
    }
}
