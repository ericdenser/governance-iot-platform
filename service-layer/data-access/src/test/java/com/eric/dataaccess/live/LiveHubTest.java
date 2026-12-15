package com.eric.dataaccess.live;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.eric.dataaccess.scope.AccessScope;
import com.eric.dataaccess.security.Caller;
import com.eric.dataaccess.support.Containers;
import com.eric.dataaccess.telemetry.TelemetryRequestTest;
import com.eric.dataaccess.web.DataAccessLimits;

import tools.jackson.databind.json.JsonMapper;

// One reader for everybody; each connection only gets its own devices and a slow one never holds the others back
class LiveHubTest {

    static class Recorder extends LiveSubscriber {
        final List<LiveEvent> got = new CopyOnWriteArrayList<>();
        volatile String closedWith;
        final CountDownLatch block;

        Recorder(Caller c, Set<String> devices, String group, int queue, CountDownLatch block) {
            super(c, devices, group, queue);
            this.block = block;
        }

        @Override
        protected void send(LiveEvent e) throws Exception {
            if (block != null) block.await();
            got.add(e);
        }

        @Override
        protected void onClose(String reason) {
            closedWith = reason;
        }
    }

    private LiveHub hub;

    @BeforeEach
    void start() {
        Containers.twoFarms();
        Containers.redis().delete("stream:telemetry");
        DataAccessLimits limits = TelemetryRequestTest.LIMITS;
        hub = new LiveHub(Containers.redis(), new AccessScope(Containers.redis()), JsonMapper.builder().build(), limits);
        hub.start();
    }

    @AfterEach
    void stop() {
        hub.stop();
    }

    private static Recorder ana(Set<String> devices, int queue, CountDownLatch block) {
        return new Recorder(new Caller("ana", false), devices, null, queue, block);
    }

    private static void telemetry(String deviceId, double temp) {
        Containers.redis().opsForStream().add("stream:telemetry", Map.of(
                "deviceId", deviceId, "type", "TELEMETRY", "timestamp", String.valueOf(System.currentTimeMillis()),
                "payload", "{\"deviceId\":\"" + deviceId + "\",\"readings\":{\"temp_c\":" + temp + "}}"));
    }

    private static void waitFor(BooleanSupplier cond) throws InterruptedException {
        long end = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!cond.getAsBoolean() && System.nanoTime() < end) Thread.sleep(20);
    }

    @Test
    void telemetryReachesOnlySubscribersThatSeeTheDevice() throws Exception {
        Recorder a = ana(Set.of(), 256, null);
        Recorder svc = new Recorder(new Caller("svc", false), Set.of(), null, 256, null);
        hub.connect(a);
        hub.connect(svc);
        Thread.sleep(300);

        telemetry("d1", 20.0);
        telemetry("d3", 30.0);
        waitFor(() -> a.got.size() >= 1 && svc.got.size() >= 1);
        Thread.sleep(200);

        assertEquals(List.of("d1"), a.got.stream().map(LiveEvent::deviceId).toList());
        assertEquals(List.of("d3"), svc.got.stream().map(LiveEvent::deviceId).toList());
        assertEquals("telemetry", a.got.get(0).event());
        assertTrue(a.got.get(0).id().matches("\\d+-\\d+"));
    }

    @Test
    void deviceEventsAreFilteredTheSameWay() throws Exception {
        Recorder a = ana(Set.of(), 256, null);
        hub.connect(a);
        Thread.sleep(300);

        Containers.redis().convertAndSend("channel:device-live", "{\"deviceId\":\"d3\",\"status\":\"ACTIVE\"}");
        Containers.redis().convertAndSend("channel:device-live", "{\"deviceId\":\"d2\",\"status\":\"ACTIVE\"}");
        waitFor(() -> !a.got.isEmpty());
        Thread.sleep(200);

        assertEquals(List.of("d2"), a.got.stream().map(LiveEvent::deviceId).toList());
        assertEquals("device", a.got.get(0).event());
    }

    @Test
    void slowSubscriberIsClosedAndOthersKeepReceiving() throws Exception {
        CountDownLatch never = new CountDownLatch(1);
        Recorder slow = ana(Set.of(), 2, never);
        Recorder fast = ana(Set.of(), 256, null);
        hub.connect(slow);
        hub.connect(fast);
        Thread.sleep(300);

        for (int i = 0; i < 10; i++) telemetry("d1", i);
        waitFor(() -> fast.got.size() == 10);

        assertEquals(10, fast.got.size());
        assertEquals("slow", slow.closedWith);
        never.countDown();
    }

    @Test
    void stuckTeardownNeverDelaysOthers() throws Exception {
        CountDownLatch never = new CountDownLatch(1);
        Recorder stuck = new Recorder(new Caller("ana", false), Set.of(), null, 2, never) {
            @Override
            protected void onClose(String reason) {
                closedWith = reason;
                try {
                    never.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        Recorder fast = ana(Set.of(), 256, null);
        hub.connect(stuck);
        hub.connect(fast);
        Thread.sleep(300);

        long start = System.nanoTime();
        for (int i = 0; i < 10; i++) telemetry("d1", i);
        waitFor(() -> fast.got.size() == 10);

        assertEquals(10, fast.got.size());
        assertTrue(System.nanoTime() - start < 3_000_000_000L);
        never.countDown();
    }

    @Test
    void readerSurvivesARedisTimeout() throws Exception {
        // a template whose commands time out quickly, so a paused Redis produces read errors
        var cfg = new org.springframework.data.redis.connection.RedisStandaloneConfiguration(Containers.REDIS.getHost(), Containers.REDIS.getMappedPort(6379));
        var client = org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(3)).build();
        var factory = new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory(cfg, client);
        factory.afterPropertiesSet();
        factory.start();
        var template = new org.springframework.data.redis.core.StringRedisTemplate(factory);
        hub.stop();
        hub = new LiveHub(template, new AccessScope(template), JsonMapper.builder().build(), TelemetryRequestTest.LIMITS);
        hub.start();
        Recorder a = ana(Set.of(), 256, null);
        hub.connect(a);
        Thread.sleep(300);

        var docker = Containers.REDIS.getDockerClient();
        docker.pauseContainerCmd(Containers.REDIS.getContainerId()).exec();
        Thread.sleep(5_000);
        docker.unpauseContainerCmd(Containers.REDIS.getContainerId()).exec();
        Thread.sleep(3_000);

        telemetry("d1", 7.0);
        waitFor(() -> !a.got.isEmpty());
        try {
            assertEquals(1, a.got.size());
        } finally {
            hub.stop();
            factory.destroy();
        }
    }

    @Test
    void oneFailingRefreshDoesNotSkipOthers() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean broken = new java.util.concurrent.atomic.AtomicBoolean();
        AccessScope flaky = new AccessScope(Containers.redis()) {
            @Override
            public Set<String> visibleDevices(Caller c) {
                if (broken.get() && c.sub().equals("svc")) throw new IllegalStateException("redis hiccup");
                return super.visibleDevices(c);
            }
        };
        hub.stop();
        hub = new LiveHub(Containers.redis(), flaky, JsonMapper.builder().build(), TelemetryRequestTest.LIMITS);
        hub.start();
        Recorder svc = new Recorder(new Caller("svc", false), Set.of(), null, 256, null);
        Recorder a = ana(Set.of(), 256, null);
        hub.connect(svc);
        hub.connect(a);

        broken.set(true);
        Containers.redis().delete("access:sub:ana");
        Containers.bumpVersion();
        waitFor(() -> a.closedWith != null);

        assertEquals("revoked", a.closedWith);
    }

    @Test
    void emptyScopeIsRefused() {
        org.junit.jupiter.api.Assertions.assertThrows(com.eric.dataaccess.scope.NotFoundException.class,
                () -> hub.connect(new Recorder(new Caller("ghost", false), Set.of(), null, 256, null)));
    }

    @Test
    void revokedSubscriberStopsWithinTwoSeconds() throws Exception {
        Recorder a = ana(Set.of(), 256, null);
        hub.connect(a);
        Containers.redis().delete("access:sub:ana");
        Containers.bumpVersion();

        waitFor(() -> a.closedWith != null);
        assertEquals("revoked", a.closedWith);
    }

    @Test
    void requestedFilterNarrowsTheScope() throws Exception {
        Recorder a = ana(Set.of("d2"), 256, null);
        hub.connect(a);
        Thread.sleep(300);

        telemetry("d1", 1.0);
        telemetry("d2", 2.0);
        waitFor(() -> !a.got.isEmpty());
        Thread.sleep(200);

        assertEquals(List.of("d2"), a.got.stream().map(LiveEvent::deviceId).toList());
    }

    private static void telemetryAt(String deviceId, String timePart, long arrivedMs) {
        Containers.redis().opsForStream().add("stream:telemetry", Map.of(
                "deviceId", deviceId, "type", "TELEMETRY", "timestamp", String.valueOf(arrivedMs),
                "payload", "{\"deviceId\":\"" + deviceId + "\",\"readings\":{\"temp_c\":1.0}" + timePart + "}"));
    }

    // A reading kept in the device buffer arrives late: time is when it was read, receivedAt when the platform got it
    @Test
    void telemetryTimeIsTheReadingTime() throws Exception {
        Recorder a = ana(Set.of(), 256, null);
        hub.connect(a);
        Thread.sleep(300);

        long arrived = java.time.Instant.parse("2026-12-14T13:00:00Z").toEpochMilli();
        telemetryAt("d1", ",\"deviceTimestamp\":1797252000.250000000,\"timeSource\":\"device\"", arrived);
        telemetryAt("d1", ",\"deviceTimestamp\":1797253200.000000000,\"timeSource\":\"server\"", arrived);
        waitFor(() -> a.got.size() >= 2);

        Map<?, ?> fromDevice = (Map<?, ?>) a.got.get(0).data();
        assertEquals("2026-12-14T12:40:00.250Z", fromDevice.get("time"));
        assertEquals("2026-12-14T13:00:00Z", fromDevice.get("receivedAt"));
        assertEquals(null, fromDevice.get("timeSource"));

        Map<?, ?> fromServer = (Map<?, ?>) a.got.get(1).data();
        assertEquals("server", fromServer.get("timeSource"));
    }
}
