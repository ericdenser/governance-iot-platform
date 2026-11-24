package com.eric.governanceApi.governanceApi.device.dto;

import java.time.Instant;

public record DeviceMapPositionDTO(
    String deviceId,
    String name,
    Double latitude,
    Double longitude,
    Instant lastSeen,
    String status,
    Double batteryMv,
    Instant batteryTs
) {}
