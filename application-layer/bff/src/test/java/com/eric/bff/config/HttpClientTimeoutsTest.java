package com.eric.bff.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

// Query clients give up on a silent upstream instead of holding the request thread forever
class HttpClientTimeoutsTest {

    private HttpServer slow;

    @BeforeEach
    void start() throws Exception {
        slow = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slow.createContext("/", ex -> {
            try {
                Thread.sleep(3000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        slow.start();
    }

    @AfterEach
    void stop() {
        slow.stop(0);
    }

    @Test
    void readTimeoutAbortsASilentUpstream() {
        var client = RestClient.builder()
                .requestFactory(HttpClientTimeouts.requestFactory(Duration.ofSeconds(1), Duration.ofMillis(300)))
                .build();
        long start = System.nanoTime();
        assertThrows(ResourceAccessException.class,
                () -> client.get().uri("http://127.0.0.1:" + slow.getAddress().getPort() + "/").retrieve().toBodilessEntity());
        long tookMs = (System.nanoTime() - start) / 1_000_000;
        assertEquals(true, tookMs < 2500, "took " + tookMs + " ms");
    }

    @Test
    void queryTimeoutsFollowTheBffPattern() {
        assertEquals(Duration.ofSeconds(5), HttpClientTimeouts.CONNECT);
        assertEquals(Duration.ofSeconds(35), HttpClientTimeouts.QUERY_READ);
    }
}
