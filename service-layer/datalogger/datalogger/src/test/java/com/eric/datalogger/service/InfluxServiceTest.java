package com.eric.datalogger.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.eric.datalogger.model.TelemetryDTO;

// The point keeps the reading time; a time the server had to supply is marked so it can be told apart
class InfluxServiceTest {

    static final Instant MEASURED = Instant.parse("2026-12-14T12:40:00.250Z");

    @Test
    void deviceTimeIsThePointTimeWithoutMark() {
        String line = InfluxService.toPoint(new TelemetryDTO("d1", Map.of("temp", 21.5f), MEASURED, "device"), Instant.now())
            .toLineProtocol();
        assertTrue(line.endsWith(" " + (MEASURED.toEpochMilli() * 1_000_000L)), line);
        assertFalse(line.contains("time_source"), line);
    }

    @Test
    void serverTimeIsMarkedAsAField() {
        Instant arrived = Instant.now().minusSeconds(5);
        String line = InfluxService.toPoint(new TelemetryDTO("d1", Map.of("temp", 21.5f), arrived, "server"), Instant.now())
            .toLineProtocol();
        assertTrue(line.contains("time_source=\"server\""), line);
        assertFalse(line.contains("device_id=d1,time_source"), "must not be a tag: " + line);
    }

    // Messages already in the stream before the upgrade have no timeSource
    @Test
    void messageWithoutTimeSourceIsNotMarked() {
        String line = InfluxService.toPoint(new TelemetryDTO("d1", Map.of("temp", 1f), MEASURED, null), Instant.now())
            .toLineProtocol();
        assertFalse(line.contains("time_source"), line);
    }
}
