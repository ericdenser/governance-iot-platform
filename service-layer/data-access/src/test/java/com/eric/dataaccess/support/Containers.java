package com.eric.dataaccess.support;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;

import org.testcontainers.containers.wait.strategy.Wait;

import com.influxdb.client.InfluxDBClient;
import com.influxdb.client.InfluxDBClientFactory;
import com.influxdb.client.domain.WritePrecision;
import com.influxdb.client.write.Point;

import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;

// One Redis for the whole run, seeded the way the govApi projection writes it
public final class Containers {

    public static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    private static StringRedisTemplate redis;

    public static final String INFLUX_TOKEN = "test-admin-token";
    public static final GenericContainer<?> INFLUX = new GenericContainer<>("influxdb:2.10-alpine")
            .withExposedPorts(8086)
            .withEnv("DOCKER_INFLUXDB_INIT_MODE", "setup")
            .withEnv("DOCKER_INFLUXDB_INIT_USERNAME", "admin")
            .withEnv("DOCKER_INFLUXDB_INIT_PASSWORD", "admin-password")
            .withEnv("DOCKER_INFLUXDB_INIT_ORG", "mackenzie")
            .withEnv("DOCKER_INFLUXDB_INIT_BUCKET", "telemetry_bucket")
            .withEnv("DOCKER_INFLUXDB_INIT_ADMIN_TOKEN", INFLUX_TOKEN)
            .waitingFor(Wait.forHttp("/health").forStatusCode(200).withStartupTimeout(Duration.ofSeconds(90)));
    private static InfluxDBClient influx;

    static {
        REDIS.start();
        INFLUX.start();
    }

    public static String influxUrl() {
        return "http://" + INFLUX.getHost() + ":" + INFLUX.getMappedPort(8086);
    }

    public static synchronized InfluxDBClient influx() {
        if (influx == null) influx = InfluxDBClientFactory.create(influxUrl(), INFLUX_TOKEN.toCharArray(), "mackenzie", "telemetry_bucket");
        return influx;
    }

    // Same shape the datalogger writes: measurement "telemetry", tag device_id, one field per reading
    public static void point(String deviceId, Instant time, Map<String, Double> readings) {
        Point p = Point.measurement("telemetry").addTag("device_id", deviceId).time(time, WritePrecision.NS);
        readings.forEach(p::addField);
        influx().getWriteApiBlocking().writePoint(p);
    }

    // A point whose time the server supplied (device without a valid clock), as the datalogger marks it
    public static void serverStampedPoint(String deviceId, Instant time, Map<String, Double> readings) {
        Point p = Point.measurement("telemetry").addTag("device_id", deviceId).time(time, WritePrecision.NS);
        readings.forEach(p::addField);
        p.addField("time_source", "server");
        influx().getWriteApiBlocking().writePoint(p);
    }

    public static void clearInflux() {
        influx().getDeleteApi().delete(OffsetDateTime.of(2000, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC),
                OffsetDateTime.now(ZoneOffset.UTC).plusDays(1), "_measurement=\"telemetry\"", "telemetry_bucket", "mackenzie");
    }

    private Containers() {}

    public static synchronized StringRedisTemplate redis() {
        if (redis == null) {
            LettuceConnectionFactory f = new LettuceConnectionFactory(
                    new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
            f.afterPropertiesSet();
            redis = new StringRedisTemplate(f);
        }
        return redis;
    }

    public static void flush() {
        redis().getConnectionFactory().getConnection().serverCommands().flushAll();
    }

    public static void device(String id, boolean revoked, String... groups) {
        redis().opsForHash().putAll("access:device:" + id, Map.of(
                "name", "name-" + id, "chip", "ESP32_S3", "firmwareVersion", "1.0.0",
                "groups", String.join(",", groups), "revoked", String.valueOf(revoked)));
        redis().opsForSet().add("access:devices", id);
    }

    public static void sub(String sub, String... deviceIds) {
        redis().opsForSet().add("access:sub:" + sub, deviceIds);
        redis().opsForSet().add("access:subs", sub);
    }

    public static void bumpVersion() {
        redis().opsForValue().increment("access:version");
    }

    // Two farms: g1 = {d1, d2} seen by ana, g2 = {d3} seen by svc
    public static void twoFarms() {
        flush();
        device("d1", false, "g1");
        device("d2", false, "g1");
        device("d3", false, "g2");
        sub("ana", "d1", "d2");
        sub("svc", "d3");
        bumpVersion();
    }
}
