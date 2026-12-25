package com.eric.agentmqtt.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

// The number behind the "readings not being stored" alert
class StreamDelayMetricsTest {

    private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    private static final String S = "stream:telemetry";
    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate redis;

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final StreamDelayMetrics metrics = new StreamDelayMetrics(redis, registry);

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

    private static void entry(long secondsAgo) {
        long ms = System.currentTimeMillis() - secondsAgo * 1000;
        redis.opsForStream().add(StreamRecords.newRecord().in(S).withId(RecordId.of(ms + "-0")).ofMap(Map.of("n", "1")));
    }

    private double delay() {
        metrics.measure();
        return registry.get("gov.stream.delay.seconds").tags("stream", "telemetry", "group", "g").gauge().value();
    }

    @Test
    void waitingIsCountedFromTheOldestMessageNotYetConfirmed() {
        entry(3600);
        redis.opsForStream().createGroup(S, ReadOffset.latest(), "g");
        // an hour of silence is not a delay
        assertEquals(0, delay());

        entry(400);
        entry(10);
        assertEquals(400, delay(), 5);

        var read = redis.opsForStream().read(Consumer.from("g", "c"), StreamReadOptions.empty().count(2),
                StreamOffset.create(S, ReadOffset.lastConsumed()));
        // read but not confirmed is still waiting
        assertEquals(400, delay(), 5);
        redis.opsForStream().acknowledge(S, "g", read.get(0).getId());
        assertEquals(10, delay(), 5);
        redis.opsForStream().acknowledge(S, "g", read.get(1).getId());
        assertEquals(0, delay());
    }

    @Test
    void anOldNumberIsNotKeptWhenItCannotBeMeasured() {
        entry(10);
        redis.opsForStream().createGroup(S, ReadOffset.from("0"), "g");
        assertEquals(10, delay(), 5);
        redis.delete(S);
        metrics.measure();
        Gauge gone = registry.find("gov.stream.delay.seconds").gauge();
        assertNull(gone);
    }
}
