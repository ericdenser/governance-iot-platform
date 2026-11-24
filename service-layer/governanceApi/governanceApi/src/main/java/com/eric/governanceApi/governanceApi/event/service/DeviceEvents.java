package com.eric.governanceApi.governanceApi.event.service;

import java.time.Instant;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.eric.governanceApi.governanceApi.event.domain.EventRegistry;
import com.eric.governanceApi.governanceApi.event.dto.EventRegistryResponseDTO;
import com.eric.governanceApi.governanceApi.event.repository.EventRegistryRepository;
import com.eric.governanceApi.governanceApi.shared.persistence.SearchSpecs;
import com.eric.governanceApi.governanceApi.shared.security.CurrentUser;

// Event history: per device, searchable list and cleanup
@Component
public class DeviceEvents {

    private final EventRegistryRepository repository;

    public DeviceEvents(EventRegistryRepository repository) {
        this.repository = repository;
    }

    public Page<EventRegistryResponseDTO> of(String deviceId, Pageable pageable) {
        return repository.findByDevice_DeviceIdOrderByOcurredAtDesc(deviceId, pageable).map(EventRegistryResponseDTO::from);
    }

    // Search on id/device, type and date; non-admins only see devices of their groups
    @Transactional(readOnly = true)
    public Page<EventRegistryResponseDTO> search(String q, String type, Instant from, Instant to, Pageable pageable) {
        Specification<EventRegistry> spec = Specification.allOf(
                SearchSpecs.textSearch(q, "eventId", "device.name", "device.deviceId"),
                SearchSpecs.equal("eventName", type == null || type.isBlank() ? null : type),
                SearchSpecs.between("ocurredAt", from, to));
        if (!CurrentUser.isAdmin()) {
            String actorId = CurrentUser.id();
            if (actorId == null) return Page.empty(pageable);
            spec = spec.and(SearchSpecs.deviceInUserGroups(actorId));
        }
        return repository.findAll(spec, SearchSpecs.newestFirst(pageable, "ocurredAt")).map(EventRegistryResponseDTO::from);
    }

    public void deleteOf(Long deviceDbId) {
        repository.deleteByDeviceId(deviceDbId);
    }
}
