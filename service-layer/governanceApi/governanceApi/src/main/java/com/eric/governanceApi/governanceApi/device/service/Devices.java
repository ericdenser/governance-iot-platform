package com.eric.governanceApi.governanceApi.device.service;

import java.util.Optional;

import org.springframework.stereotype.Component;

import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.device.repository.DeviceRepository;

// What other modules may ask about devices; the repository stays inside this module
@Component
public class Devices {

    private final DeviceRepository repository;

    public Devices(DeviceRepository repository) {
        this.repository = repository;
    }

    public Optional<Device> find(String deviceId) {
        return repository.findByDeviceId(deviceId);
    }

    public Device save(Device device) {
        return repository.save(device);
    }

    // Devices running, keeping for rollback or trying to install this version
    public long countUsing(Long firmwareVersionDbId) {
        return repository.countDevicesReferencingVersion(firmwareVersionDbId);
    }
}
