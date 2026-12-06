package com.eric.governanceApi.governanceApi.access;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;

import com.eric.governanceApi.governanceApi.access.service.AccessSnapshot;
import com.eric.governanceApi.governanceApi.access.service.AccessWriter;

// The data-access service reads these keys: they must match the database after every write, with nothing left over
class AccessWriterTest {

    private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate redis;

    private final AccessWriter writer = new AccessWriter(redis);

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

    private static Map<String, String> fields(String name, boolean revoked) {
        return Map.of("name", name, "chip", "ESP32_S3", "firmwareVersion", "1.0.0", "groups", "g1", "revoked", String.valueOf(revoked));
    }

    private static final AccessSnapshot SNAP_A = new AccessSnapshot(
            Map.of("ana", Set.of("d1", "d2"), "sub-svc", Set.of("d1", "d2", "d3")),
            Map.of("d1", fields("d1", false), "d2", fields("d2", true), "d3", fields("d3", false)));

    @Test
    void writesOneSetPerSubAndOneHashPerDevice() {
        writer.write(SNAP_A);

        assertEquals(Set.of("d1", "d2"), redis.opsForSet().members("access:sub:ana"));
        assertEquals(Map.<Object, Object>copyOf(fields("d2", true)), redis.opsForHash().entries("access:device:d2"));
        assertEquals(Set.of("ana", "sub-svc"), redis.opsForSet().members("access:subs"));
        assertEquals(Set.of("d1", "d2", "d3"), redis.opsForSet().members("access:devices"));
        assertEquals("1", redis.opsForValue().get("access:version"));
    }

    @Test
    void aSubThatLostEverythingAndADeletedDeviceDisappear() {
        writer.write(SNAP_A);
        writer.write(new AccessSnapshot(Map.of("sub-svc", Set.of("d1")), Map.of("d1", fields("d1", false))));

        assertFalse(redis.hasKey("access:sub:ana"));
        assertFalse(redis.hasKey("access:device:d2"));
        assertEquals(Set.of("d1"), redis.opsForSet().members("access:sub:sub-svc"));
        assertEquals("2", redis.opsForValue().get("access:version"));
    }

    @Test
    void noTemporaryKeysAreLeftBehind() {
        writer.write(SNAP_A);

        assertTrue(redis.keys("access:*:next").isEmpty());
        assertTrue(redis.keys("*:next").isEmpty());
    }

    @Test
    void anEmptySnapshotClearsEverything() {
        writer.write(SNAP_A);
        writer.write(new AccessSnapshot(Map.of(), Map.of()));

        assertEquals(Set.of("access:version"), redis.keys("access:*"));
    }

    @Test
    void aRedisOutageReachesTheCallerSoTheRebuildIsRetried() {
        LettuceConnectionFactory dead = new LettuceConnectionFactory(new RedisStandaloneConfiguration("localhost", 1));
        dead.afterPropertiesSet();
        AccessWriter offline = new AccessWriter(new StringRedisTemplate(dead));

        assertThrows(RuntimeException.class, () -> offline.write(SNAP_A));
        dead.destroy();
    }

    @Test
    void aWriteThatDiesHalfwayLeavesNoKeyTheNextWriteCannotRemove() {
        writer.write(new AccessSnapshot(Map.of("ana", Set.of("d1")), Map.of("d1", fields("d1", false))));

        // bob's key is written, then Redis fails before the index is swapped
        StringRedisTemplate flaky = spy(redis);
        doThrow(new RedisConnectionFailureException("down")).when(flaky).rename("access:subs:next", "access:subs");
        AccessWriter failing = new AccessWriter(flaky);
        assertThrows(RuntimeException.class, () -> failing.write(new AccessSnapshot(
                Map.of("ana", Set.of("d1"), "bob", Set.of("d1")), Map.of("d1", fields("d1", false)))));
        assertTrue(redis.hasKey("access:sub:bob"));

        // bob is revoked: the next full write must take his key away
        writer.write(new AccessSnapshot(Map.of("ana", Set.of("d1")), Map.of("d1", fields("d1", false))));

        assertFalse(redis.hasKey("access:sub:bob"));
    }
}
