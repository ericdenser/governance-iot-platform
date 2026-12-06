package com.eric.dataaccess.device;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.eric.dataaccess.scope.AccessScope;
import com.eric.dataaccess.web.DataAccessLimits;

// Builds device views from the projection and the hot state hashes (device:{id}:last), one pipeline per call
@Component
public class DeviceDirectory {

    private final StringRedisTemplate redis;
    private final AccessScope scope;
    private final DataAccessLimits limits;

    public DeviceDirectory(StringRedisTemplate redis, AccessScope scope, DataAccessLimits limits) {
        this.redis = redis;
        this.scope = scope;
        this.limits = limits;
    }

    public List<DeviceView> list(Set<String> ids) {
        if (ids.isEmpty()) return List.of();
        List<String> order = List.copyOf(ids);
        Map<String, Map<String, String>> fields = scope.deviceFields(order);
        List<Object> live = redis.executePipelined((RedisCallback<Object>) conn -> {
            for (String id : order) conn.hashCommands().hGetAll(("device:" + id + ":last").getBytes(StandardCharsets.UTF_8));
            return null;
        });

        Instant onlineSince = Instant.now().minus(limits.onlineWindow());
        List<DeviceView> out = new ArrayList<>(order.size());
        for (int i = 0; i < order.size(); i++) {
            String id = order.get(i);
            Map<String, String> f = fields.getOrDefault(id, Map.of());
            Map<String, String> h = new HashMap<>();
            if (i < live.size() && live.get(i) instanceof Map<?, ?> m) m.forEach((k, v) -> h.put(String.valueOf(k), String.valueOf(v)));

            boolean revoked = "true".equals(f.get("revoked"));
            Instant lastSeen = epochMillis(h.get("last_seen"));
            out.add(new DeviceView(
                    id,
                    f.get("name"),
                    AccessScope.groupsOf(f).stream().sorted().toList(),
                    blankToNull(f.get("chip")),
                    blankToNull(f.get("firmwareVersion")),
                    revoked ? "REVOKED" : h.get("status"),
                    !revoked && lastSeen != null && lastSeen.isAfter(onlineSince),
                    lastSeen,
                    h.get("health"),
                    blankToNull(h.get("health_reason")),
                    number(h.get("latitude")),
                    number(h.get("longitude"))));
        }
        out.sort(Comparator.comparing((DeviceView d) -> d.name() == null ? "" : d.name()).thenComparing(DeviceView::deviceId));
        return out;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private static Instant epochMillis(String s) {
        try {
            return s == null ? null : Instant.ofEpochMilli(Long.parseLong(s));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Double number(String s) {
        try {
            return s == null ? null : Double.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
