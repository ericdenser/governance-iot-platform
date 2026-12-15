package com.eric.datalogger.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.RedisStreamCommands.XClaimOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;

import com.eric.datalogger.model.TelemetryDTO;
import com.fasterxml.jackson.databind.ObjectMapper;

// Influx going down (once or many times) must not lose telemetry, however long it takes
class TelemetryStreamConsumerTest {

    private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate redis;

    private final InfluxService influx = mock(InfluxService.class);
    private final AtomicBoolean influxUp = new AtomicBoolean(true);
    private final Set<String> stored = ConcurrentHashMap.newKeySet();
    private TelemetryStreamConsumer consumer;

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
    void setUp() {
        redis.getConnectionFactory().getConnection().serverCommands().flushAll();
        when(influx.isUp()).thenAnswer(i -> influxUp.get());
        doAnswer(i -> {
            if (!influxUp.get()) throw new InfluxUnavailableException("down", null);
            List<TelemetryDTO> batch = i.getArgument(0);
            batch.forEach(d -> stored.add(d.deviceId()));
            return null;
        }).when(influx).writeTelemetryBatch(anyList());
        consumer = new TelemetryStreamConsumer(factory, redis, influx, new ObjectMapper(), "0", 0);
    }

    @AfterEach
    void tearDown() {
        consumer.stop();
    }

    private static void add(String deviceId) {
        redis.opsForStream().add("stream:telemetry", Map.of("payload", "{\"deviceId\":\"" + deviceId + "\",\"readings\":{\"t\":1.0}}"));
    }

    private void waitFor(int count) throws InterruptedException {
        for (int i = 0; i < 150 && stored.size() < count; i++) {
            consumer.flushBuffered();
            Thread.sleep(100);
        }
    }

    private long pending() {
        return redis.opsForStream().pending("stream:telemetry", "datalogger-group").getTotalPendingMessages();
    }

    @Test
    void whatArrivesWhileInfluxIsDownIsWrittenWhenItReturnsWithoutWaitingForTheSweep() throws Exception {
        consumer.start();
        influxUp.set(false);
        for (int i = 0; i < 5; i++) add("down-" + i);
        Thread.sleep(1500);
        consumer.flushBuffered();
        influxUp.set(true);
        for (int i = 0; i < 5; i++) add("up-" + i);

        waitFor(10);
        assertEquals(10, stored.size(), "stored: " + stored);
    }

    // Many sweeps during a flapping Influx raise the delivery count; that is not a reason to drop the reading
    @Test
    void manyDeliveriesAreNotDiscarded() throws Exception {
        redis.opsForStream().createGroup("stream:telemetry", ReadOffset.from("0"), "datalogger-group");
        add("flapped");
        var read = redis.opsForStream().read(Consumer.from("datalogger-group", "other"),
                StreamOffset.create("stream:telemetry", ReadOffset.lastConsumed()));
        for (int i = 0; i < 6; i++) {
            redis.opsForStream().claim("stream:telemetry", "datalogger-group", "other",
                    XClaimOptions.minIdle(Duration.ZERO).ids(read.get(0).getId()));
        }

        consumer.sweepPendingMessages();
        consumer.flushBuffered();

        assertEquals(Set.of("flapped"), stored);
        assertEquals(0, pending());
    }
}
