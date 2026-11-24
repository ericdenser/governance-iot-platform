package com.eric.governanceApi.governanceApi.event.handler;

import org.springframework.stereotype.Component;

import com.eric.governanceApi.governanceApi.event.domain.EventType;
import com.eric.governanceApi.governanceApi.device.repository.DeviceRepository;
import com.eric.governanceApi.governanceApi.event.repository.EventRegistryRepository;

@Component
public class DeviceHealthRecoveredHandler extends DeviceHealthHandler {

    public DeviceHealthRecoveredHandler(DeviceRepository deviceRepository, EventRegistryRepository eventRegistryRepository) {
        super(deviceRepository, eventRegistryRepository);
    }

    @Override
    public EventType handles() { return EventType.DEVICE_HEALTH_RECOVERED; }
}
