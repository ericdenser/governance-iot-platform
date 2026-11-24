package com.eric.governanceApi.governanceApi.event.handler;

import org.springframework.stereotype.Component;

import com.eric.governanceApi.governanceApi.event.domain.EventType;
import com.eric.governanceApi.governanceApi.device.repository.DeviceRepository;
import com.eric.governanceApi.governanceApi.event.repository.EventRegistryRepository;

@Component
public class DeviceHealthWarningHandler extends DeviceHealthHandler {

    public DeviceHealthWarningHandler(DeviceRepository deviceRepository, EventRegistryRepository eventRegistryRepository) {
        super(deviceRepository, eventRegistryRepository);
    }

    @Override
    public EventType handles() { return EventType.DEVICE_HEALTH_WARNING; }
}
