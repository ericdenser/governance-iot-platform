package com.eric.governanceApi.governanceApi.device.domain;

import java.time.Instant;


public record DeviceSummaryProjection(
    String deviceId, 
    String name, 
    DeviceStatus status, 
    String macAddress,

    String firmwareId, 
    String firmwareName, 
    String firmwareVersionId, 
    String version,
    
    Instant createdAt, 
    Instant lastSeen,
    String issuedByActorId, 
    String issuedByUsername,
    DeviceHealth health,
    String healthReason,
    TargetChip chip,
    String hardwareModel
) {}