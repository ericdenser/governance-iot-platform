package com.eric.datalogger.model;

import java.time.Instant;
import java.util.Map;

// timeSource "server": the device had no valid clock and deviceTimestamp is the arrival time at the platform
public record TelemetryDTO(
    String deviceId,
    Map<String, Float> readings,
    Instant deviceTimestamp,
    String timeSource
) {}
