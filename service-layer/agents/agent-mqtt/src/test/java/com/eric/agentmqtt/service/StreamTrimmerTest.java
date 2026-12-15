package com.eric.agentmqtt.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;

// The stream may only lose what every consumer group already acknowledged, and keeps a recent tail for live resume
class StreamTrimmerTest {

    private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate redis;

    private static final String S = "stream:telemetry";
    private static final long KEEP_MS = 120_000;
    private static final long NOW = 10_000_000;

    private final StreamTrimmer trimmer = new StreamTrimmer(redis, KEEP_MS);

    @BeforeAll
    static void start() {
        REDIS.start();
        factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
    }

    @AfterAll
    static void stop() {
        factory.destroy();
        REDIS.stop();
    }

    @BeforeEach
    void empty() {
        redis.getConnectionFactory().getConnection().serverCommands().flushAll();
    }

    // ten entries at ms 1000..1009, long before the kept tail
    private static void tenOldEntries() {
        for (int i = 0; i < 10; i++) {
            redis.opsForStream().add(StreamRecords.newRecord().in(S).withId(RecordId.of((1000 + i) + "-0")).ofMap(Map.of("n", "" + i)));
        }
    }

    private static List<MapRecord<String, Object, Object>> read(String group, int count) {
        return redis.opsForStream().read(Consumer.from(group, "c"), StreamReadOptions.empty().count(count),
                StreamOffset.create(S, ReadOffset.lastConsumed()));
    }

    private static void ack(String group, List<MapRecord<String, Object, Object>> records) {
        records.forEach(r -> redis.opsForStream().acknowledge(S, group, r.getId()));
    }

    private static String firstId() {
        return redis.opsForStream().range(S, Range.unbounded()).get(0).getId().getValue();
    }

    @Test
    void removesOnlyWhatEveryGroupAcknowledged() {
        tenOldEntries();
        redis.opsForStream().createGroup(S, ReadOffset.from("0"), "datalogger-group");
        redis.opsForStream().createGroup(S, ReadOffset.from("0"), "hotstate-group");
        ack("datalogger-group", read("datalogger-group", 6));
        var hot = read("hotstate-group", 8);
        ack("hotstate-group", hot.subList(0, 3));

        trimmer.trim(S, NOW);

        assertEquals(7L, redis.opsForStream().size(S));
        assertEquals("1003-0", firstId());
    }

    @Test
    void unreadEntriesAreKept() {
        tenOldEntries();
        redis.opsForStream().createGroup(S, ReadOffset.from("0"), "datalogger-group");

        trimmer.trim(S, NOW);

        assertEquals(10L, redis.opsForStream().size(S));
    }

    @Test
    void recentEntriesAreKeptEvenWhenAcknowledged() {
        tenOldEntries();
        redis.opsForStream().createGroup(S, ReadOffset.from("0"), "datalogger-group");
        ack("datalogger-group", read("datalogger-group", 10));

        trimmer.trim(S, 1000 + KEEP_MS + 5);

        assertEquals("1005-0", firstId());
    }

    @Test
    void allAcknowledgedAndOldLeavesOnlyTheLastDelivered() {
        tenOldEntries();
        redis.opsForStream().createGroup(S, ReadOffset.from("0"), "datalogger-group");
        ack("datalogger-group", read("datalogger-group", 10));

        trimmer.trim(S, NOW);

        assertEquals(1L, redis.opsForStream().size(S));
    }

    @Test
    void streamWithoutGroupsIsLeftAlone() {
        tenOldEntries();

        trimmer.trim(S, NOW);

        assertEquals(10L, redis.opsForStream().size(S));
    }
}
