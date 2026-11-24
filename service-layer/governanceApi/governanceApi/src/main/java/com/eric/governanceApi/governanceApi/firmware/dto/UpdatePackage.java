package com.eric.governanceApi.governanceApi.firmware.dto;

import java.util.Map;

import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;

// A version cleared for sending, with the payload the device downloads it from
public record UpdatePackage(FirmwareVersion version, Map<String, Object> payload) {
}
