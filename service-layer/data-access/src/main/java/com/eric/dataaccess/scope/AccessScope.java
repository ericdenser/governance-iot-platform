package com.eric.dataaccess.scope;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.eric.dataaccess.security.Caller;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

// Reads the govApi's access projection; sets are kept in memory until access:version changes
@Component
public class AccessScope {

    public static final String SUB_PREFIX = "access:sub:";
    public static final String DEVICE_PREFIX = "access:device:";
    public static final String DEVICES_INDEX = "access:devices";
    public static final String VERSION = "access:version";
    private static final String ADMIN_KEY = "\u0000admin";

    private record Versioned<T>(String version, T value) {}

    private final StringRedisTemplate redis;
    // Also time-bounded: a version number can repeat if the streams Redis is ever reset
    private static final java.time.Duration MAX_AGE = java.time.Duration.ofMinutes(1);
    private final Cache<String, Versioned<Set<String>>> sets;
    private final Cache<String, Versioned<Map<String, String>>> devices;

    @org.springframework.beans.factory.annotation.Autowired
    public AccessScope(StringRedisTemplate redis) {
        this(redis, com.github.benmanes.caffeine.cache.Ticker.systemTicker());
    }

    public AccessScope(StringRedisTemplate redis, com.github.benmanes.caffeine.cache.Ticker ticker) {
        this.redis = redis;
        this.sets = Caffeine.newBuilder().maximumSize(10_000).expireAfterWrite(MAX_AGE).ticker(ticker).build();
        this.devices = Caffeine.newBuilder().maximumSize(50_000).expireAfterWrite(MAX_AGE).ticker(ticker).build();
    }

    public String version() {
        String v = redis.opsForValue().get(VERSION);
        return v == null ? "0" : v;
    }

    public Set<String> visibleDevices(Caller c) {
        String version = version();
        String key = c.admin() ? ADMIN_KEY : c.sub();
        Versioned<Set<String>> hit = sets.getIfPresent(key);
        if (hit != null && hit.version().equals(version)) return hit.value();

        Set<String> read = redis.opsForSet().members(c.admin() ? DEVICES_INDEX : SUB_PREFIX + c.sub());
        Set<String> value = read == null ? Set.of() : Set.copyOf(read);
        sets.put(key, new Versioned<>(version, value));
        return value;
    }

    public void requireDevice(Caller c, String deviceId) {
        if (!visibleDevices(c).contains(deviceId)) throw new NotFoundException();
    }

    // Every id must be visible: one outside the scope fails the whole request
    public Set<String> requireDevices(Caller c, Collection<String> ids) {
        Set<String> visible = visibleDevices(c);
        if (ids.isEmpty() || !visible.containsAll(ids)) throw new NotFoundException();
        return new LinkedHashSet<>(ids);
    }

    // A group counts as in scope only through devices the caller already sees
    public Set<String> devicesOfGroup(Caller c, String groupId) {
        Set<String> visible = visibleDevices(c);
        Set<String> out = new HashSet<>();
        deviceFields(visible).forEach((id, fields) -> {
            if (groupsOf(fields).contains(groupId)) out.add(id);
        });
        if (out.isEmpty()) throw new NotFoundException();
        return out;
    }

    public static Set<String> groupsOf(Map<String, String> fields) {
        String g = fields.getOrDefault("groups", "");
        if (g.isBlank()) return Set.of();
        return Arrays.stream(g.split(",")).filter(s -> !s.isBlank()).collect(Collectors.toSet());
    }

    // Projection fields of each device (name, chip, firmwareVersion, groups, revoked); one pipeline for the misses
    public Map<String, Map<String, String>> deviceFields(Collection<String> ids) {
        String version = version();
        Map<String, Map<String, String>> out = new HashMap<>();
        List<String> missing = ids.stream().filter(id -> {
            Versioned<Map<String, String>> hit = devices.getIfPresent(id);
            if (hit != null && hit.version().equals(version)) {
                out.put(id, hit.value());
                return false;
            }
            return true;
        }).toList();
        if (missing.isEmpty()) return out;

        List<Object> rows = redis.executePipelined((RedisCallback<Object>) conn -> {
            for (String id : missing) conn.hashCommands().hGetAll((DEVICE_PREFIX + id).getBytes(StandardCharsets.UTF_8));
            return null;
        });
        for (int i = 0; i < missing.size(); i++) {
            Map<String, String> fields = new HashMap<>();
            if (i < rows.size() && rows.get(i) instanceof Map<?, ?> m) m.forEach((k, v) -> fields.put(String.valueOf(k), String.valueOf(v)));
            Map<String, String> value = Map.copyOf(fields);
            devices.put(missing.get(i), new Versioned<>(version, value));
            out.put(missing.get(i), value);
        }
        return out;
    }
}
