package com.eric.governanceApi.governanceApi.command.service;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Component;

import com.eric.governanceApi.governanceApi.command.dto.CommandRecordResponseDTO;
import com.eric.governanceApi.governanceApi.command.repository.CommandBatchRepository;
import com.eric.governanceApi.governanceApi.command.repository.CommandRecordRepository;

// Commands a device received, for the device module
@Component
public class CommandHistory {

    private final CommandRecordRepository records;
    private final CommandBatchRepository batches;

    public CommandHistory(CommandRecordRepository records, CommandBatchRepository batches) {
        this.records = records;
        this.batches = batches;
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
