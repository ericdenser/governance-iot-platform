package com.eric.dataaccess.live;

// One live event: telemetry (id = stream entry id), device (live state), gap (resume point lost)
public record LiveEvent(String event, String id, String deviceId, Object data) {}
