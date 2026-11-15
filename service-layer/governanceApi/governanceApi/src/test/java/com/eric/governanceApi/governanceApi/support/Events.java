package com.eric.governanceApi.governanceApi.support;

import java.time.Instant;
import java.util.Map;

import com.eric.governanceApi.governanceApi.model.request.DeviceEventWebhookDTO;
import com.eric.governanceApi.governanceApi.model.request.DeviceInfoDTO;

// Builders for the events the event-handler service posts to the API
public final class Events {

    public static final Instant AT = Instant.parse("2026-01-10T12:00:00Z");

    private Events() {}

    public static DeviceEventWebhookDTO of(String type, String deviceId) {
        return of(type, deviceId, null, null, null, null);
    }

    public static DeviceEventWebhookDTO withVersion(String type, String deviceId, String reportedVersion) {
        return of(type, deviceId, reportedVersion, null, null, null);
    }

    public static DeviceEventWebhookDTO withParams(String type, String deviceId, String reportedVersion,
                                                   Map<String, Object> params) {
        return of(type, deviceId, reportedVersion, params, null, null);
    }

    public static DeviceEventWebhookDTO withDetails(String type, String deviceId, Map<String, Object> details) {
        return of(type, deviceId, null, null, null, details);
    }

    public static DeviceEventWebhookDTO withSensors(String type, String deviceId, String activeSensors,
                                                    Map<String, Object> details) {
        return of(type, deviceId, null, null, activeSensors, details);
    }

    private static DeviceEventWebhookDTO of(String type, String deviceId, String reportedVersion,
                                            Map<String, Object> params, String activeSensors,
                                            Map<String, Object> details) {
        return new DeviceEventWebhookDTO(type, deviceId, "PREVIOUS", "NEW",
                new DeviceInfoDTO("AA:BB:CC:DD:EE:FF", reportedVersion, "wifi", null, params, activeSensors),
                AT, details);
    }
}
