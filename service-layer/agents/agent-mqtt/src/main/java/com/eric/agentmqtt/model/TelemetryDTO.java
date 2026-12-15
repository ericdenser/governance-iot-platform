package com.eric.agentmqtt.model;

import java.time.Instant;
import java.util.Map;

// timeSource "device": deviceTimestamp is the reading time from the firmware; "server": the device had no valid clock and it is the arrival time
public record TelemetryDTO(
    String deviceId,
    Map<String, Float> readings,
    Instant deviceTimestamp,
    String timeSource
) {}
