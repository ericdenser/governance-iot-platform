package com.eric.governanceApi.governanceApi.device.domain;

public enum DeviceStatus {
    PENDING,
    PROVISIONING,
    ACTIVE, 
    REVOKED,
    OTA_PENDING,
    COMMAND_PENDING,
    CRITICAL_BATTERY
}
