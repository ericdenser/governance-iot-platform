package com.eric.dataaccess.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.HashMap;

import org.junit.jupiter.api.Test;

// The query text keeps the storage-friendly order and never carries raw client text
class FluxQueriesTest {

    private final FluxQueries flux = new FluxQueries("telemetry_bucket");

    private static TelemetryRequest req(String... kv) {
        Map<String, String> p = new HashMap<>();
        p.put("devices", "d1,d2");
        p.put("from", "2026-12-01T10:07:00Z");
        p.put("to", "2026-12-01T15:52:00Z");
        for (int i = 0; i < kv.length; i += 2) p.put(kv[i], kv[i + 1]);
        return TelemetryRequest.parse(p, TelemetryRequestTest.LIMITS);
    }

    @Test
    void rawQueryFiltersEveryRequestedDevice() {
        String q = flux.raw(req(), new LinkedHashSet<>(List.of("d1", "d2")), 10);
        assertTrue(q.contains("r[\"device_id\"] == \"d1\" or r[\"device_id\"] == \"d2\""), q);
    }

    @Test
    void tzAddsTimezoneLocation() {
        String q = flux.aggregated(req("every", "1d", "tz", "America/Sao_Paulo"), new LinkedHashSet<>(List.of("d1")));
        assertTrue(q.contains("import \"timezone\""), q);
        assertTrue(q.contains("timezone.location(name: \"America/Sao_Paulo\")"), q);
    }

    @Test
    void filtersComeBeforePivot() {
        for (String q : List.of(
                flux.raw(req("fields", "temp"), new LinkedHashSet<>(List.of("d1")), 10),
                flux.aggregated(req("every", "1h", "fields", "temp"), new LinkedHashSet<>(List.of("d1"))))) {
            int pivot = q.indexOf("pivot(");
            int lastFilter = q.lastIndexOf("filter(");
            assertTrue(pivot > lastFilter, q);
            assertTrue(q.indexOf("range(") < q.indexOf("filter("), q);
            int agg = q.indexOf("aggregateWindow(");
            assertTrue(agg < pivot, q);
        }
    }

    @Test
    void rawRangeStartsAtTheCursor() {
        String cursor = new Cursor(Instant.parse("2026-12-01T12:00:00Z"), "d1").encode();
        String q = flux.raw(req("cursor", cursor), new LinkedHashSet<>(List.of("d1")), 10);
        assertTrue(q.contains("range(start: 2026-12-01T12:00:00Z"), q);
        assertTrue(q.contains("r._time > 2026-12-01T12:00:00Z or (r._time == 2026-12-01T12:00:00Z and r.device_id > \"d1\")"), q);
    }

    @Test
    void aggregatedBoundsAlignToEvery() {
        String q = flux.aggregated(req("every", "1h"), new LinkedHashSet<>(List.of("d1")));
        assertTrue(q.contains("range(start: 2026-12-01T10:00:00Z, stop: 2026-12-01T16:00:00Z)"), q);
    }

    @Test
    void escapeNeutralizesQuotes() {
        assertEquals("\"a\\\"b\"", FluxQueries.str("a\"b"));
        assertEquals("\"a\\\\b\"", FluxQueries.str("a\\b"));
        assertEquals("\"\\${x}\"", FluxQueries.str("${x}"));
    }
}
