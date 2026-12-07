package com.eric.dataaccess.live;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import com.eric.dataaccess.support.Containers;
import com.eric.dataaccess.support.ServerTest;

// SSE and WebSocket deliver the same scoped events over a real server, with connection limits and heartbeats
@TestPropertySource(properties = "data-access.stream.heartbeat=200ms")
class StreamRouteTest extends ServerTest {

    private final HttpClient http = HttpClient.newHttpClient();
    private final List<CompletableFuture<?>> open = new ArrayList<>();

    @BeforeEach
    void seed() {
        Containers.twoFarms();
        Containers.sub("bob", "d1");
        Containers.sub("cid", "d1");
        Containers.bumpVersion();
    }

    @Test
    void callerWithoutDevicesIs404() throws Exception {
        Containers.redis().delete("access:sub:svc");
        Containers.bumpVersion();
        assertNotNull(waitLine(sse("", "tok-svc"), "STATUS 404"));
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
    void clientDisconnectIsNotLoggedAsError(org.springframework.boot.test.system.CapturedOutput out) throws Exception {
        try (java.net.Socket s = new java.net.Socket("localhost", port)) {
            s.getOutputStream().write(("GET /data/v1/stream HTTP/1.1\r\nHost: localhost\r\nAccept: text/event-stream\r\n"
                    + "Authorization: Bearer tok-ana\r\n\r\n").getBytes());
            s.getOutputStream().flush();
            assertTrue(s.getInputStream().read(new byte[256]) > 0);
        }
        Thread.sleep(1_500);
        assertFalse(out.getAll().contains("Unhandled error"), "disconnect logged as error");
        assertFalse(out.getAll().contains("Failure in @ExceptionHandler"), "handler tried to write JSON on an event stream");
    }

    @AfterEach
    void closeAll() {
        open.forEach(f -> f.cancel(true));
    }

    private BlockingQueue<String> sse(String query, String token) {
        BlockingQueue<String> lines = new LinkedBlockingQueue<>();
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url("/data/v1/stream" + query))).header("Accept", "text/event-stream");
        if (token != null) req.header("Authorization", "Bearer " + token);
        CompletableFuture<HttpResponse<Stream<String>>> f = http.sendAsync(req.build(), HttpResponse.BodyHandlers.ofLines());
        open.add(f.thenAccept(res -> {
            lines.add("STATUS " + res.statusCode());
            res.body().forEach(lines::add);
        }));
        return lines;
    }

    private static String waitLine(BlockingQueue<String> lines, String contains) throws InterruptedException {
        long end = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < end) {
            String l = lines.poll(100, TimeUnit.MILLISECONDS);
            if (l != null && l.contains(contains)) return l;
        }
        return null;
    }

    private static void telemetry(String deviceId) {
        Containers.redis().opsForStream().add("stream:telemetry", Map.of(
                "deviceId", deviceId, "type", "TELEMETRY", "timestamp", String.valueOf(System.currentTimeMillis()),
                "payload", "{\"deviceId\":\"" + deviceId + "\",\"readings\":{\"temp_c\":1.5}}"));
    }

    @Test
    void sseDeliversTelemetryOfOwnDevicesOnly() throws Exception {
        BlockingQueue<String> lines = sse("", "tok-ana");
        assertNotNull(waitLine(lines, "STATUS 200"));
        Thread.sleep(500);
        telemetry("d3");
        telemetry("d1");

        String data = waitLine(lines, "data:");
        assertNotNull(data);
        assertTrue(data.contains("\"deviceId\":\"d1\""), data);
        assertFalse(data.contains("d3"), data);
    }

    @Test
    void wsDeliversTheSameEvents() throws Exception {
        BlockingQueue<String> got = new LinkedBlockingQueue<>();
        WebSocket socket = http.newWebSocketBuilder().header("Authorization", "Bearer tok-ana")
                .buildAsync(URI.create(ws("/data/v1/ws")), new WebSocket.Listener() {
                    public CompletionStage<?> onText(WebSocket w, CharSequence data, boolean last) {
                        got.add(data.toString());
                        w.request(1);
                        return null;
                    }
                }).get(5, TimeUnit.SECONDS);
        Thread.sleep(500);
        telemetry("d3");
        telemetry("d1");

        String msg = got.poll(5, TimeUnit.SECONDS);
        assertNotNull(msg);
        assertTrue(msg.contains("\"event\":\"telemetry\"") && msg.contains("\"deviceId\":\"d1\""), msg);
        socket.abort();
    }

    @Test
    void sixthConnectionOfASubIs429() throws Exception {
        for (int i = 0; i < 5; i++) assertNotNull(waitLine(sse("", "tok-bob"), "STATUS 200"));
        assertNotNull(waitLine(sse("", "tok-bob"), "STATUS 429"));
    }

    @Test
    void failedWsHandshakesDoNotHoldSlots() throws Exception {
        for (int i = 0; i < 5; i++) {
            HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create(url("/data/v1/ws")))
                    .header("Authorization", "Bearer tok-cid").build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, res.statusCode());
        }
        assertNotNull(waitLine(sse("", "tok-cid"), "STATUS 200"));
    }

    @Test
    void noTokenIs401OnBoth() throws Exception {
        assertNotNull(waitLine(sse("", null), "STATUS 401"));
        CompletionException e = assertThrows(CompletionException.class, () -> http.newWebSocketBuilder()
                .buildAsync(URI.create(ws("/data/v1/ws")), new WebSocket.Listener() {}).join());
        assertEquals(401, ((WebSocketHandshakeException) e.getCause()).getResponse().statusCode());
    }

    @Test
    void foreignGroupFilterIs404() throws Exception {
        BlockingQueue<String> lines = sse("?group=g2", "tok-ana");
        assertNotNull(waitLine(lines, "STATUS 404"));
        assertNotNull(waitLine(lines, "NOT_FOUND"));
    }

    @Test
    void heartbeatArrives() throws Exception {
        BlockingQueue<String> lines = sse("", "tok-ana");
        assertNotNull(waitLine(lines, "STATUS 200"));
        assertNotNull(waitLine(lines, ":"));
    }
}
