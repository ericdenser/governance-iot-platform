package com.eric.governanceApi.governanceApi.device.service;

// What a data reader sees of a device besides its live state; firmwareVersion is null when none is known
public record DeviceCard(String deviceId, String name, String chip, String firmwareVersion, boolean revoked) {}
