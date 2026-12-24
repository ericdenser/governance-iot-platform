package com.eric.governanceApi.governanceApi.device.dto;

import java.time.Instant;

import com.eric.governanceApi.governanceApi.command.dto.PendingCommandDTO;
import com.eric.governanceApi.governanceApi.device.domain.DeviceHealth;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;

public record DeviceSummaryDTO(
    String deviceId,
    String name,
    DeviceStatus status,
    DeviceHealth health,
    String healthReason,
    String chip,
    String hardwareModel,
    String macAddress,

    // contexto do firmware
    String firmwareId,  // pode ser null caso device esteja pending
    String firmwareName,
    String firmwareVersionId,
    String firmwareVersion,

    Instant createdAt,
    Instant lastSeen,
    String issuedByActorId,
    String issuedByUsername,
    Double batteryMv,
    Instant batteryTs,
    Double rssi,
    Instant rssiTs,
    Double tempC,
    Instant tempTs,
    PendingCommandDTO pendingCommand   // null when nothing is being executed
) {

}
