package com.eric.dataaccess.device;

import java.time.Instant;
import java.util.List;

// One device as the data API shows it: projection fields plus live state
public record DeviceView(
        String deviceId,
        String name,
        List<String> groups,
        String chip,
        String firmwareVersion,
        String status,
        boolean online,
        Instant lastSeen,
        String health,
        String healthReason,
        Double lat,
        Double lon) {}
