package com.eric.governanceApi.governanceApi.error.service;

import java.time.Instant;

import org.springframework.stereotype.Component;

import com.eric.governanceApi.governanceApi.error.domain.DeviceError;
import com.eric.governanceApi.governanceApi.error.domain.ErrorStatus;
import com.eric.governanceApi.governanceApi.error.repository.ErrorRecordRepository;

// Error bookkeeping other modules can trigger
@Component
public class DeviceErrors {

    private final ErrorRecordRepository repository;

    public DeviceErrors(ErrorRecordRepository repository) {
        this.repository = repository;
    }

    // Marks the latest error of this kind as fixed
    public void resolveLatest(String deviceId, DeviceError error, Instant at) {
        repository.findFirstByDevice_DeviceIdAndErrorOrderByReportedAtDesc(deviceId, error).ifPresent(record -> {
            record.setFixedAt(at);
            record.setStatus(ErrorStatus.FIXED);
        });
    }
}
