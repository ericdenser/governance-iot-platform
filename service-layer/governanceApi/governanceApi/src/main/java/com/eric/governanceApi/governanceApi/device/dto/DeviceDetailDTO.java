package com.eric.governanceApi.governanceApi.device.dto;

import com.eric.governanceApi.governanceApi.firmware.dto.FirmwareSummaryDTO;
import com.eric.governanceApi.governanceApi.firmware.dto.FirmwareVersionSummaryDTO;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import com.eric.governanceApi.governanceApi.device.domain.DeviceHealth;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;
import com.eric.governanceApi.governanceApi.live.service.HotStateService.LiveState;

public record DeviceDetailDTO(
    String deviceId,
    String name,
    DeviceStatus status,
    DeviceHealth health,
    String healthReason,
    String chip,
    String hardwareModel,
    String macAddress,
    Instant createdAt,
    Instant lastSeen,
    FirmwareSummaryDTO firmware,
    FirmwareVersionSummaryDTO firmwareVersion,
    Map<String, Boolean> sensorStatus,
    String issuedByActorId,
    String issuedByUsername,
    Double lastLatitude,
    Double lastLongitude,
    // Bateria/RSSI/tempC vem só do hot state (não persiste no CMDB) — null se
    // device sem sensor correspondente ou ainda não publicou a reading.
    Double batteryMv,
    Instant batteryTs,
    Double rssi,
    Instant rssiTs,
    Double tempC,
    Instant tempTs,
    String wifiSsid,
    String backupSsid
) {
    public static DeviceDetailDTO from(Device device, LiveState liveState) {
        FirmwareVersion v = device.getFirmwareVersion();

        return new DeviceDetailDTO(
            device.getDeviceId(),
            device.getName(),
            device.getStatus(),
            device.getHealth(),
            device.getHealthReason(),
            device.getChip(),
            device.getHardwareModel(),
            device.getMacAddress(),
            device.getCreatedAt(),
            preferLive(liveState.lastSeen(), device.getLastSeen()),
            v != null ? FirmwareSummaryDTO.from(v.getFirmware()) : null,
            v != null ? FirmwareVersionSummaryDTO.from(v) : null,
            new HashMap<>(device.getSensorStatus()),
            device.getIssuedByActorId(),
            device.getIssuedByUsername(),
            preferLive(liveState.latitude(), device.getLastLatitude()),
            preferLive(liveState.longitude(), device.getLastLongitude()),
            liveState.batteryMv(),
            liveState.batteryTs(),
            liveState.rssi(),
            liveState.rssiTs(),
            liveState.tempC(),
            liveState.tempTs(),
            device.getWifiSsid(),
            device.getBackupSsid()
        );
    }

     private static <T> T preferLive(T live, T fallback) {
        return live != null ? live : fallback;
    }
}
