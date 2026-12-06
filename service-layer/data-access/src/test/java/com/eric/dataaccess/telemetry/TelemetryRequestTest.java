package com.eric.dataaccess.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.eric.dataaccess.web.DataAccessLimits;

// Nothing from the client reaches a query unless it passed these checks
class TelemetryRequestTest {

    static final DataAccessLimits LIMITS = limits(200_000, Duration.ofSeconds(30));

    public static DataAccessLimits limits(int cachePoints, Duration influxCallTimeout) {
        return new DataAccessLimits(366, 10_000, 5_000, 30, 20, 4, 50, Duration.ofMinutes(5), 4, influxCallTimeout,
                new DataAccessLimits.Cache(cachePoints, Duration.ofSeconds(10), Duration.ofMinutes(5), Duration.ofSeconds(5)));
    }

    private static Map<String, String> base() {
        Map<String, String> p = new HashMap<>();
        p.put("devices", "d1");
        p.put("from", "2026-12-01T00:00:00Z");
        p.put("to", "2026-12-02T00:00:00Z");
        return p;
    }

    private static Map<String, String> with(String k, String v) {
        Map<String, String> p = base();
        p.put(k, v);
        return p;
    }

    private static void bad(Map<String, String> p) {
        assertThrows(IllegalArgumentException.class, () -> TelemetryRequest.parse(p, LIMITS));
    }

    @Test
    void rejectsFluxInjectionInDevices() {
        bad(with("devices", "d1\") |> drop(columns: [\"x\"]) //"));
        bad(with("devices", "d1,${x}"));
    }

    @Test
    void rejectsInjectionInFields() {
        bad(with("fields", "temp\"or true"));
        bad(with("fields", "temp\n|> yield()"));
    }

    @Test
    void rejectsBadTz() {
        Map<String, String> p = with("every", "1h");
        p.put("tz", "Foo/Bar");
        bad(p);
        p.put("tz", "America/Sao_Paulo\")");
        bad(p);
    }

    @Test
    void rejectsPeriodOverLimit() {
        Map<String, String> p = base();
        p.put("from", "2025-01-01T00:00:00Z");
        p.put("to", "2026-01-03T00:00:00Z");
        bad(p);
    }

    @Test
    void rejectsEveryBelow10s() {
        bad(with("every", "5s"));
        bad(with("every", "2d"));
        bad(with("every", "1w"));
    }

    @Test
    void rejectsTooManyPoints() {
        Map<String, String> p = with("every", "10s");
        p.put("from", "2026-11-01T00:00:00Z");
        p.put("to", "2026-12-01T00:00:00Z");
        bad(p);
    }

    @Test
    void fnWithoutEveryIsRejected() {
        bad(with("fn", "max"));
        Map<String, String> p = with("every", "1h");
        p.put("fn", "drop");
        bad(p);
    }

    @Test
    void tamperedCursorIsRejected() {
        bad(with("cursor", "!!!"));
        bad(with("cursor", Cursor.encodeRaw("12|d1\"")));
    }

    @Test
    void cursorOutsideThePeriodIsRejected() {
        bad(with("cursor", new Cursor(Instant.parse("2000-01-01T00:00:00Z"), "d1").encode()));
        bad(with("cursor", new Cursor(Instant.parse("2026-12-05T00:00:00Z"), "d1").encode()));
    }

    @Test
    void fromMustBeBeforeTo() {
        Map<String, String> p = base();
        p.put("from", "2026-12-03T00:00:00Z");
        bad(p);
    }

    @Test
    void acceptsAValidAggregatedRequest() {
        Map<String, String> p = with("every", "1h");
        p.put("fn", "max");
        p.put("tz", "America/Sao_Paulo");
        p.put("fields", "temp,rssi");
        TelemetryRequest r = TelemetryRequest.parse(p, LIMITS);
        assertEquals(Duration.ofHours(1), r.every());
        assertEquals("max", r.fn());
        assertEquals(Instant.parse("2026-12-01T00:00:00Z"), r.from());
    }
}
