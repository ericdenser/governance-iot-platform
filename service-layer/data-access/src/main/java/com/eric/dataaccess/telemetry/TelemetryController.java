package com.eric.dataaccess.telemetry;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.eric.dataaccess.scope.AccessScope;
import com.eric.dataaccess.scope.NotFoundException;
import com.eric.dataaccess.security.Caller;
import com.eric.dataaccess.web.DataAccessLimits;
import com.eric.dataaccess.web.QueryAuditInterceptor;
import com.influxdb.query.FluxRecord;

import jakarta.servlet.http.HttpServletRequest;

@RestController
@RequestMapping("/data/v1")
public class TelemetryController {

    // timeSource "server" only when the device had no valid clock and the time is the arrival at the platform
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Point(String deviceId, Instant time, Map<String, Double> readings, String timeSource) {}

    public record Page(List<Point> points, String next) {}

    private static final Set<String> NOT_READINGS = Set.of("result", "table", "_time", "device_id", "_start", "_stop", "_measurement");
    private static final Duration RECENT = Duration.ofMinutes(10);

    private final AccessScope scope;
    private final FluxQueries queries;
    private final InfluxReader influx;
    private final QueryCache cache;
    private final DataAccessLimits limits;

    public TelemetryController(AccessScope scope, FluxQueries queries, InfluxReader influx, QueryCache cache, DataAccessLimits limits) {
        this.scope = scope;
        this.queries = queries;
        this.influx = influx;
        this.cache = cache;
        this.limits = limits;
    }

    @GetMapping("/telemetry")
    public Page telemetry(@RequestParam Map<String, String> params, Authentication auth, HttpServletRequest http) {
        TelemetryRequest r = TelemetryRequest.parse(params, limits);
        Set<String> devices = resolve(Caller.from(auth), r);
        if (devices.size() > limits.maxDevicesPerQuery()) throw new IllegalArgumentException("No máximo " + limits.maxDevicesPerQuery() + " devices por consulta");
        r.checkPoints(devices.size(), limits.maxPoints());

        Duration ttl = r.alignedTo().isAfter(Instant.now().minus(RECENT)) ? limits.cache().recentTtl() : limits.cache().closedTtl();
        // Later raw pages are almost never asked twice; caching them would only fill memory
        Page page = r.cursor() != null
                ? raw(r, devices)
                : cache.get(key(r, devices), ttl, () -> r.aggregated() ? aggregated(r, devices) : raw(r, devices), p -> p.points().size());
        http.setAttribute(QueryAuditInterceptor.DEVICES, devices.size());
        http.setAttribute(QueryAuditInterceptor.POINTS, page.points().size());
        return page;
    }

    // Scope first: every listed device must be visible, a group must be one the caller reaches
    private Set<String> resolve(Caller c, TelemetryRequest r) {
        if (r.group() == null) return scope.requireDevices(c, r.devices());
        Set<String> ofGroup = scope.devicesOfGroup(c, r.group());
        if (r.devices().isEmpty()) return new TreeSet<>(ofGroup);
        Set<String> listed = scope.requireDevices(c, r.devices());
        listed.retainAll(ofGroup);
        if (listed.isEmpty()) throw new NotFoundException();
        return listed;
    }

    private Page raw(TelemetryRequest r, Set<String> devices) {
        int size = limits.rawPageSize();
        List<Point> points = points(influx.run(queries.raw(r, devices, size + 1)));
        if (points.size() <= size) return new Page(points, null);
        List<Point> page = new ArrayList<>(points.subList(0, size));
        Point last = page.get(size - 1);
        return new Page(page, new Cursor(last.time(), last.deviceId()).encode());
    }

    private Page aggregated(TelemetryRequest r, Set<String> devices) {
        return new Page(points(influx.run(queries.aggregated(r, devices))), null);
    }

    private static List<Point> points(List<FluxRecord> records) {
        List<Point> out = new ArrayList<>(records.size());
        for (FluxRecord rec : records) {
            Map<String, Double> readings = new LinkedHashMap<>();
            rec.getValues().forEach((k, v) -> {
                if (!NOT_READINGS.contains(k) && v instanceof Number n) readings.put(k, n.doubleValue());
            });
            String source = "server".equals(rec.getValues().get("time_source")) ? "server" : null;
            if (!readings.isEmpty()) out.add(new Point(String.valueOf(rec.getValueByKey("device_id")), rec.getTime(), readings, source));
        }
        return out;
    }

    private static String key(TelemetryRequest r, Set<String> devices) {
        return String.join("|",
                r.aggregated() ? "agg" : "raw",
                String.join(",", new TreeSet<>(devices)),
                String.join(",", new TreeSet<>(r.fields())),
                String.valueOf(r.alignedFrom()), String.valueOf(r.alignedTo()),
                String.valueOf(r.every()), String.valueOf(r.fn()), String.valueOf(r.tz()),
                r.cursor() == null ? "" : r.cursor().encode());
    }
}
