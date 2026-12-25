package com.eric.governanceApi.governanceApi.device.service;

import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

    public List<String> allIds() {
        return repository.findAllDeviceIds();
    }

    // Devices expected to report: activated and not revoked
    public List<String> idsInService() {
        return repository.findDeviceIdsByStatusNotIn(List.of(DeviceStatus.PENDING, DeviceStatus.PROVISIONING, DeviceStatus.REVOKED));
    }

    // deviceId -> hardware profile code
    public Map<String, String> hardwareById() {
        Map<String, String> out = new LinkedHashMap<>();
        for (Object[] row : repository.findAllDeviceChips()) out.put((String) row[0], (String) row[1]);
        return out;
    }

    // Every device with what data readers need to list it
    public List<DeviceCard> cards() {
        return repository.findAllCards().stream().map(r -> new DeviceCard((String) r[0], (String) r[1], (String) r[2],
                (String) r[3], r[4] == DeviceStatus.REVOKED)).toList();
    }

    public Optional<String> nameOf(String deviceId) {
        return repository.findNameByDeviceId(deviceId);
    }

    // Devices in any group of the user
    public List<String> idsVisibleTo(String userId) {
        return repository.findDeviceIdsByUserGroups(userId);
    }

    // Devices running, keeping for rollback or trying to install this version
    public long countUsing(Long firmwareVersionDbId) {
        return repository.countDevicesReferencingVersion(firmwareVersionDbId);
    }
}
