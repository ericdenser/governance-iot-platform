package com.eric.dataaccess.telemetry;

import java.time.Instant;
import java.util.Collection;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

// Builds Flux from validated requests: range first, filters before pivot so the storage engine does the narrowing
@Component
public class FluxQueries {

    private final String bucket;

    public FluxQueries(@Value("${influxdb.bucket}") String bucket) {
        this.bucket = bucket;
    }

    // Defense in depth: values are already whitelisted, and still escaped as Flux string literals
    public static String str(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("${", "\\${") + "\"";
    }

    public String latest(String deviceId, int lookbackDays) {
        return from()
                + "  |> range(start: -" + lookbackDays + "d)\n"
                + measurement()
                + "  |> filter(fn: (r) => r[\"device_id\"] == " + str(deviceId) + ")\n"
                + "  |> last()\n";
    }

    // First rows after the cursor; limit per series before pivot keeps the read small
    public String raw(TelemetryRequest r, Collection<String> devices, int limit) {
        Instant start = r.cursor() == null ? r.from() : r.cursor().time();
        StringBuilder q = new StringBuilder(from())
                .append("  |> range(start: ").append(start).append(", stop: ").append(r.to()).append(")\n")
                .append(measurement())
                .append(deviceFilter(devices))
                .append(fieldFilter(r));
        if (r.cursor() != null) {
            Instant t = r.cursor().time();
            q.append("  |> filter(fn: (r) => r._time > ").append(t).append(" or (r._time == ").append(t)
             .append(" and r.device_id > ").append(str(r.cursor().deviceId())).append("))\n");
        }
        return q.append("  |> limit(n: ").append(limit).append(")\n")
                .append(pivot())
                .append("  |> group()\n")
                .append("  |> sort(columns: [\"_time\", \"device_id\"])\n")
                .append("  |> limit(n: ").append(limit).append(")\n")
                .toString();
    }

    public String aggregated(TelemetryRequest r, Collection<String> devices) {
        String location = r.tz() == null ? "" : ", location: timezone.location(name: " + str(r.tz().getId()) + ")";
        return (r.tz() == null ? "" : "import \"timezone\"\n")
                + from()
                + "  |> range(start: " + r.alignedFrom() + ", stop: " + r.alignedTo() + ")\n"
                + measurement()
                + deviceFilter(devices)
                + fieldFilter(r)
                + notTimeSource()
                + "  |> aggregateWindow(every: " + flux(r.every()) + ", fn: " + r.fn() + ", createEmpty: false" + location + ")\n"
                + pivot()
                + "  |> group()\n"
                + "  |> sort(columns: [\"_time\", \"device_id\"])\n";
    }

    private String from() {
        return "from(bucket: " + str(bucket) + ")\n";
    }

    private static String measurement() {
        return "  |> filter(fn: (r) => r[\"_measurement\"] == \"telemetry\")\n";
    }

    private static String deviceFilter(Collection<String> devices) {
        return "  |> filter(fn: (r) => " + devices.stream().map(d -> "r[\"device_id\"] == " + str(d)).collect(Collectors.joining(" or ")) + ")\n";
    }

    // Text mark on server-stamped points: not a reading, and mean/sum would fail on it
    private static String notTimeSource() {
        return "  |> filter(fn: (r) => r[\"_field\"] != \"time_source\")\n";
    }

    private static String fieldFilter(TelemetryRequest r) {
        if (r.fields().isEmpty()) return "";
        return "  |> filter(fn: (r) => " + r.fields().stream().map(f -> "r[\"_field\"] == " + str(f)).collect(Collectors.joining(" or ")) + ")\n";
    }

    private static String pivot() {
        return "  |> pivot(rowKey: [\"_time\", \"device_id\"], columnKey: [\"_field\"], valueColumn: \"_value\")\n"
             + "  |> drop(columns: [\"_start\", \"_stop\", \"_measurement\"])\n";
    }

    private static String flux(java.time.Duration every) {
        return every.toSeconds() + "s";
    }
}
