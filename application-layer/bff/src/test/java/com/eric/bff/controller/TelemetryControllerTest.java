package com.eric.bff.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.queryParam;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.hamcrest.Matchers.startsWith;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

// The chart's history now comes from data-access, with the user's token, as an aggregated window
class TelemetryControllerTest {

    private static final Instant NOW = Instant.parse("2026-12-06T12:00:00Z");

    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final TelemetryController controller = new TelemetryController(builder.build(), "http://data-access:8091",
            Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void seriesGoesToDataAccessWithEveryAndMean() {
        server.expect(requestTo(startsWith("http://data-access:8091/data/v1/telemetry?")))
                .andExpect(method(HttpMethod.GET))
                .andExpect(queryParam("devices", "abc"))
                .andExpect(queryParam("every", "5m"))
                .andExpect(queryParam("fn", "mean"))
                .andExpect(queryParam("from", "2026-12-06T06%3A00%3A00Z"))
                .andExpect(queryParam("to", "2026-12-06T12%3A00%3A00Z"))
                .andRespond(withSuccess("{\"points\":[],\"next\":null}", MediaType.APPLICATION_JSON));

        var res = controller.getSeries("abc", 360, "5m");

        assertEquals("{\"points\":[],\"next\":null}", res.getBody());
        server.verify();
    }

    @Test
    void severalDevicesGoInOneCall() {
        server.expect(requestTo(startsWith("http://data-access:8091/data/v1/telemetry?")))
                .andExpect(queryParam("devices", "a%2Cb%2Cc"))
                .andExpect(queryParam("every", "1m"))
                .andRespond(withSuccess("{\"points\":[],\"next\":null}", MediaType.APPLICATION_JSON));

        controller.getSeriesOfMany("a,b,c", 60, "1m");

        server.verify();
    }

    @Test
    void dataAccess404ReachesTheSpaAs404() {
        server.expect(requestTo(startsWith("http://data-access:8091/data/v1/telemetry?")))
                .andRespond(withStatus(HttpStatus.NOT_FOUND));

        RestClientResponseException e = assertThrows(RestClientResponseException.class, () -> controller.getSeries("abc", 60, "1m"));
        assertEquals(404, e.getStatusCode().value());
    }
}
