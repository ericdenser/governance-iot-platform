package com.eric.dataaccess.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.web.server.ResponseStatusException;

// Influx trouble becomes a quick 503, never a hung request or a 500
@ExtendWith(OutputCaptureExtension.class)
class InfluxReaderTest {

    @Test
    void influxDownIs503() {
        InfluxReader reader = new InfluxReader("http://127.0.0.1:1", "t", "mackenzie", "telemetry_bucket", TelemetryRequestTest.LIMITS);
        ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> reader.latest("d1"));
        assertEquals(503, e.getStatusCode().value());
        reader.close();
    }

    // A server that answers one byte at a time never trips the idle timeout; the whole-call limit must cut it
    @Test
    void slowStreamIsCutByTheCallTimeout() throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            Thread trickle = new Thread(() -> {
                try (Socket s = server.accept(); OutputStream out = s.getOutputStream()) {
                    s.getInputStream().read(new byte[8192]);
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: text/csv\r\nTransfer-Encoding: chunked\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    for (int i = 0; i < 100; i++) {
                        out.write("1\r\n,\r\n".getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        Thread.sleep(200);
                    }
                } catch (Exception ignored) {
                    // client gave up
                }
            });
            trickle.setDaemon(true);
            trickle.start();

            InfluxReader reader = new InfluxReader("http://127.0.0.1:" + server.getLocalPort(), "t", "mackenzie", "telemetry_bucket",
                    TelemetryRequestTest.limits(1_000, Duration.ofSeconds(1)));
            long start = System.nanoTime();
            ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> reader.latest("d1"));
            assertEquals(503, e.getStatusCode().value());
            assertTrue(System.nanoTime() - start < 5_000_000_000L);
            reader.close();
        }
    }

    // A recreated InfluxDB invalidates the read token; the log must say how to fix it
    @Test
    void rejectedTokenTellsHowToFixIt(CapturedOutput out) throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            Thread answer = new Thread(() -> {
                try (Socket s = server.accept(); OutputStream o = s.getOutputStream()) {
                    s.getInputStream().read(new byte[8192]);
                    String body = "{\"code\":\"unauthorized\",\"message\":\"unauthorized access\"}";
                    o.write(("HTTP/1.1 401 Unauthorized\r\nContent-Type: application/json\r\nContent-Length: " + body.length()
                            + "\r\nConnection: close\r\n\r\n" + body).getBytes(StandardCharsets.US_ASCII));
                } catch (Exception ignored) {
                    // client gave up
                }
            });
            answer.setDaemon(true);
            answer.start();

            InfluxReader reader = new InfluxReader("http://127.0.0.1:" + server.getLocalPort(), "t", "mackenzie", "telemetry_bucket",
                    TelemetryRequestTest.LIMITS);
            ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> reader.latest("d1"));
            assertEquals(503, e.getStatusCode().value());
            assertTrue(out.getOut().contains("make influx-read-token"), out.getOut());
            reader.close();
        }
    }
}
