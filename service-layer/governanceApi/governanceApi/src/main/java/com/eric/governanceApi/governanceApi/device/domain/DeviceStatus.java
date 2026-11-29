package com.eric.governanceApi.governanceApi.device.domain;

public enum DeviceStatus {
    PENDING,
    PROVISIONING,
    ACTIVE, 
    REVOKED,
    COMMAND_PENDING,
    CRITICAL_BATTERY
}
