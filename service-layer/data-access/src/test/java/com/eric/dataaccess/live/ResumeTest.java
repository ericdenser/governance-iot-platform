package com.eric.dataaccess.live;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.eric.dataaccess.scope.AccessScope;
import com.eric.dataaccess.security.Caller;
import com.eric.dataaccess.support.Containers;
import com.eric.dataaccess.telemetry.TelemetryRequestTest;

import tools.jackson.databind.json.JsonMapper;

// A reconnecting client gets what it missed exactly once, or a gap signal when the stream no longer has it
class ResumeTest {

    private LiveHub hub;

    @BeforeEach
    void start() {
        Containers.twoFarms();
        Containers.redis().delete("stream:telemetry");
        hub = new LiveHub(Containers.redis(), new AccessScope(Containers.redis()), JsonMapper.builder().build(), TelemetryRequestTest.LIMITS);
        hub.start();
    }

    @AfterEach
    void stop() {
        hub.stop();
    }

    private static String telemetry(String deviceId) {
        return Containers.redis().opsForStream().add("stream:telemetry", Map.of(
                "deviceId", deviceId, "type", "TELEMETRY", "timestamp", String.valueOf(System.currentTimeMillis()),
                "payload", "{\"deviceId\":\"" + deviceId + "\",\"readings\":{\"temp_c\":1.0}}")).getValue();
    }

    private static LiveHubTest.Recorder ana() {
        return new LiveHubTest.Recorder(new Caller("ana", false), Set.of(), null, 256, null);
    }

    private static void waitFor(BooleanSupplier cond) throws InterruptedException {
        long end = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!cond.getAsBoolean() && System.nanoTime() < end) Thread.sleep(20);
    }

    @Test
    void resumeSendsWhatWasMissedOnce() throws Exception {
        String e1 = telemetry("d1");
        String e2 = telemetry("d1");
        telemetry("d3");
        String e4 = telemetry("d2");

        LiveHubTest.Recorder a = ana();
        hub.connect(a, e1);
        String e5 = telemetry("d1");
        waitFor(() -> a.got.size() >= 3);
        Thread.sleep(300);

        assertEquals(List.of(e2, e4, e5), a.got.stream().map(LiveEvent::id).toList());
    }

    @Test
    void expiredIdSendsGap() throws Exception {
        String e1 = telemetry("d1");
        telemetry("d1");
        String e3 = telemetry("d1");
        Containers.redis().opsForStream().trim("stream:telemetry", 1);

        LiveHubTest.Recorder a = ana();
        hub.connect(a, e1);
        waitFor(() -> !a.got.isEmpty());

        assertEquals("gap", a.got.get(0).event());
        waitFor(() -> a.got.size() >= 2);
        assertEquals(e3, a.got.get(1).id());
    }

    @Test
    void truncatedResumeGapPointsToWhereLiveStarts() throws Exception {
        hub.stop();
        var l = TelemetryRequestTest.LIMITS;
        var s = l.stream();
        var small = new com.eric.dataaccess.web.DataAccessLimits(l.maxPeriodDays(), l.maxPoints(), l.rawPageSize(), l.latestLookbackDays(),
                l.maxQueriesPerSecond(), l.maxConcurrentPerSub(), l.maxDevicesPerQuery(), l.onlineWindow(), l.influxMaxConcurrent(),
                l.influxCallTimeout(), l.cache(),
                new com.eric.dataaccess.web.DataAccessLimits.Stream(s.maxPerSub(), s.maxConnections(), s.queueSize(), s.heartbeat(), 2, s.scopeCheck()));
        hub = new LiveHub(Containers.redis(), new AccessScope(Containers.redis()), JsonMapper.builder().build(), small);
        hub.start();
        String e1 = telemetry("d1");
        String e2 = telemetry("d1");
        String e3 = telemetry("d1");
        telemetry("d1");
        String e5 = telemetry("d1");

        LiveHubTest.Recorder a = ana();
        hub.connect(a, e1);
        String e6 = telemetry("d1");
        waitFor(() -> a.got.size() >= 4);
        Thread.sleep(300);

        assertEquals(List.of(e2, e3), a.got.subList(0, 2).stream().map(LiveEvent::id).toList());
        assertEquals("gap", a.got.get(2).event());
        assertEquals(e5, ((Map<?, ?>) a.got.get(2).data()).get("resumedAt"));
        assertEquals(List.of(e6), a.got.subList(3, a.got.size()).stream().map(LiveEvent::id).toList());
    }

    @Test
    void connectDoesNotWaitForTheReplay() throws Exception {
        String first = telemetry("d1");
        for (int i = 0; i < 300; i++) telemetry("d1");
        LiveHubTest.Recorder slow = new LiveHubTest.Recorder(new Caller("ana", false), Set.of(), null, 256, null) {
            @Override
            protected void send(LiveEvent e) throws Exception {
                Thread.sleep(2);
                super.send(e);
            }
        };

        long start = System.nanoTime();
        hub.connect(slow, first);
        assertTrue(System.nanoTime() - start < 300_000_000L, "connect waited for the replay");
        waitFor(() -> slow.got.size() >= 300);
        assertEquals(300, slow.got.size());
    }

    @Test
    void malformedIdIs400() {
        assertThrows(IllegalArgumentException.class, () -> hub.connect(ana(), "9300000000000000000-0"));
        assertThrows(IllegalArgumentException.class, () -> hub.connect(ana(), "abc"));
        assertThrows(IllegalArgumentException.class, () -> hub.connect(ana(), "1-2\n3"));
    }

    @Test
    void resumeNeverIncludesOtherFarms() throws Exception {
        String e1 = telemetry("d1");
        telemetry("d3");
        String e3 = telemetry("d1");

        LiveHubTest.Recorder a = ana();
        hub.connect(a, e1);
        waitFor(() -> !a.got.isEmpty());
        Thread.sleep(300);

        assertEquals(List.of(e3), a.got.stream().map(LiveEvent::id).toList());
    }
}
