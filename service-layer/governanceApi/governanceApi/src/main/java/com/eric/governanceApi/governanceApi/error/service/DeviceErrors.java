package com.eric.governanceApi.governanceApi.error.service;

import java.time.Instant;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.eric.governanceApi.governanceApi.error.domain.DeviceError;
import com.eric.governanceApi.governanceApi.error.domain.ErrorRecord;
import com.eric.governanceApi.governanceApi.error.domain.ErrorStatus;
import com.eric.governanceApi.governanceApi.error.dto.ErrorRecordResponseDTO;
import com.eric.governanceApi.governanceApi.error.repository.ErrorRecordRepository;
import com.eric.governanceApi.governanceApi.shared.persistence.SearchSpecs;
import com.eric.governanceApi.governanceApi.shared.security.CurrentUser;

// Error history: per device, searchable list, resolution and cleanup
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

    public Page<ErrorRecordResponseDTO> of(String deviceId, Pageable pageable) {
        return repository.findByDevice_DeviceId(deviceId, pageable).map(ErrorRecordResponseDTO::from);
    }

    // Search on id/device/message, error code, status and date; non-admins only see their groups
    @Transactional(readOnly = true)
    public Page<ErrorRecordResponseDTO> search(String q, DeviceError code, ErrorStatus status,
                                               Instant from, Instant to, Pageable pageable) {
        Specification<ErrorRecord> spec = Specification.allOf(
                SearchSpecs.textSearch(q, "errorId", "message", "device.name", "device.deviceId"),
                SearchSpecs.equal("error", code),
                SearchSpecs.equal("status", status),
                SearchSpecs.between("reportedAt", from, to));
        if (!CurrentUser.isAdmin()) {
            String actorId = CurrentUser.id();
            if (actorId == null) return Page.empty(pageable);
            spec = spec.and(SearchSpecs.deviceInUserGroups(actorId));
        }
        return repository.findAll(spec, SearchSpecs.newestFirst(pageable, "reportedAt")).map(ErrorRecordResponseDTO::from);
    }

    public void deleteOf(Long deviceDbId) {
        repository.deleteByDeviceId(deviceDbId);
    }
}
