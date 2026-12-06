package com.eric.governanceApi.governanceApi.access.service;

import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

// Writes the access picture to the streams Redis, where data-access reads it; each key is built aside and swapped in
@Slf4j
@Component
public class AccessWriter {

    public static final String SUB_PREFIX = "access:sub:";
    public static final String DEVICE_PREFIX = "access:device:";
    public static final String SUBS_INDEX = "access:subs";
    public static final String DEVICES_INDEX = "access:devices";
    public static final String VERSION = "access:version";
    private static final String NEXT = ":next";

    private final StringRedisTemplate redis;

    public AccessWriter(StringRedisTemplate redis) {
        this.redis = redis;
    }

    // Failures reach the caller (the projector retries); the index always lists every key written, so none is orphaned
    public synchronized void write(AccessSnapshot snapshot) {
        Set<String> subs = snapshot.devicesBySub().keySet();
        Set<String> devices = snapshot.deviceFields().keySet();
        Set<String> previousSubs = members(SUBS_INDEX);
        Set<String> previousDevices = members(DEVICES_INDEX);

        addToIndex(SUBS_INDEX, subs);
        addToIndex(DEVICES_INDEX, devices);
        snapshot.devicesBySub().forEach((sub, ids) -> swapSet(SUB_PREFIX + sub, ids));
        snapshot.deviceFields().forEach((id, fields) -> swapHash(DEVICE_PREFIX + id, fields));

        dropStale(previousSubs, SUB_PREFIX, subs);
        dropStale(previousDevices, DEVICE_PREFIX, devices);
        swapSet(SUBS_INDEX, subs);
        swapSet(DEVICES_INDEX, devices);

        redis.opsForValue().increment(VERSION);
        log.debug("Access written: {} subject(s), {} device(s)", subs.size(), devices.size());
    }

    private Set<String> members(String index) {
        Set<String> m = redis.opsForSet().members(index);
        return m == null ? Set.of() : m;
    }

    private void addToIndex(String index, Set<String> ids) {
        if (!ids.isEmpty()) redis.opsForSet().add(index, ids.toArray(String[]::new));
    }

    private void swapSet(String key, Collection<String> members) {
        if (members.isEmpty()) {
            redis.delete(key);
            return;
        }
        String tmp = key + NEXT;
        redis.delete(tmp);
        redis.opsForSet().add(tmp, members.toArray(String[]::new));
        redis.rename(tmp, key);
    }

    private void swapHash(String key, Map<String, String> fields) {
        String tmp = key + NEXT;
        redis.delete(tmp);
        redis.opsForHash().putAll(tmp, fields);
        redis.rename(tmp, key);
    }

    // Keys listed in the previous index (which includes any half-finished write) but gone from this picture
    private void dropStale(Set<String> previous, String prefix, Set<String> current) {
        Set<String> stale = new HashSet<>(previous);
        stale.removeAll(current);
        if (!stale.isEmpty()) redis.delete(stale.stream().map(prefix::concat).toList());
    }
}
