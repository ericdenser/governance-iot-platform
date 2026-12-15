package com.eric.dataaccess.telemetry;

import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.in;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MvcResult;

import com.eric.dataaccess.support.Containers;
import com.eric.dataaccess.support.RouteTest;
import com.jayway.jsonpath.JsonPath;

// History of the devices in scope: raw pages that cover every point once, aggregated windows, cached results
@TestPropertySource(properties = {"data-access.raw-page-size=3", "data-access.cache.recent-ttl=100ms"})
class TelemetryRouteTest extends RouteTest {

    @MockitoSpyBean
    InfluxReader influx;

    static Instant base;

    @BeforeEach
    void seed() {
        Containers.twoFarms();
        Containers.device("d2", true, "g1");
        Containers.bumpVersion();
        Containers.clearInflux();
        base = Instant.now().truncatedTo(ChronoUnit.HOURS).minus(10, ChronoUnit.HOURS);
        for (int i = 0; i < 7; i++) {
            Instant t = base.plus(i * 10L, ChronoUnit.MINUTES);
            Containers.point("d1", t, Map.of("temp", (double) i, "hum", 50.0 + i));
            Containers.point("d2", t, Map.of("temp", 100.0 + i));
            Containers.point("d3", t, Map.of("temp", 200.0 + i));
        }
        clearInvocations(influx);
    }

    private static String from() {
        return base.minus(1, ChronoUnit.HOURS).toString();
    }

    @Test
    void rawPagesThroughEveryPointOnce() throws Exception {
        List<Double> temps = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            var req = get("/data/v1/telemetry").param("devices", "d1").param("from", from()).param("to", Instant.now().toString())
                    .with(as("ana", "ROLE_USER"));
            if (cursor != null) req.param("cursor", cursor);
            MvcResult res = mvc.perform(req).andExpect(status().isOk()).andReturn();
            String body = res.getResponse().getContentAsString();
            List<Double> page = JsonPath.read(body, "$.points[*].readings.temp");
            temps.addAll(page);
            cursor = JsonPath.read(body, "$.next");
            pages++;
        } while (cursor != null && pages < 10);

        assertEquals(List.of(0.0, 1.0, 2.0, 3.0, 4.0, 5.0, 6.0), temps);
        assertEquals(3, pages);
    }

    @Test
    void aggregatedReturnsOneRowPerWindow() throws Exception {
        mvc.perform(get("/data/v1/telemetry").param("devices", "d1").param("from", base.toString())
                        .param("to", base.plus(2, ChronoUnit.HOURS).toString()).param("every", "1h").param("fn", "max")
                        .with(as("ana", "ROLE_USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.points", hasSize(2)))
                .andExpect(jsonPath("$.points[0].readings.temp").value(5.0))
                .andExpect(jsonPath("$.points[1].readings.temp").value(6.0))
                .andExpect(jsonPath("$.next", nullValue()));
    }

    @Test
    void foreignDeviceInListIs404() throws Exception {
        mvc.perform(get("/data/v1/telemetry").param("devices", "d1,d3").param("from", from()).param("to", Instant.now().toString())
                        .with(as("ana", "ROLE_USER")))
                .andExpect(status().isNotFound());
    }

    @Test
    void groupOutsideScopeIs404() throws Exception {
        mvc.perform(get("/data/v1/telemetry").param("group", "g2").param("from", from()).param("to", Instant.now().toString())
                        .with(as("ana", "ROLE_USER")))
                .andExpect(status().isNotFound());
    }

    @Test
    void groupSelectsItsDevices() throws Exception {
        mvc.perform(get("/data/v1/telemetry").param("group", "g1").param("from", from()).param("to", Instant.now().toString())
                        .param("every", "1h").with(as("ana", "ROLE_USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.points[*].deviceId", everyItem(in(List.of("d1", "d2")))));
    }

    @Test
    void revokedDeviceHistoryIsReadable() throws Exception {
        mvc.perform(get("/data/v1/telemetry").param("devices", "d2").param("from", from()).param("to", Instant.now().toString())
                        .with(as("ana", "ROLE_USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.points", hasSize(3)))
                .andExpect(jsonPath("$.points[0].readings.temp").value(100.0));
    }

    @Test
    void adminReadsAnyDevice() throws Exception {
        mvc.perform(get("/data/v1/telemetry").param("devices", "d3").param("from", from()).param("to", Instant.now().toString())
                        .with(as("root", "ROLE_ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.points[0].deviceId").value("d3"));
    }

    @Test
    void sameAggregatedQueryHitsInfluxOnce() throws Exception {
        for (int i = 0; i < 2; i++) {
            mvc.perform(get("/data/v1/telemetry").param("devices", "d1").param("from", base.toString())
                            .param("to", base.plus(2, ChronoUnit.HOURS).toString()).param("every", "1h")
                            .with(as("ana", "ROLE_USER")))
                    .andExpect(status().isOk());
        }
        verify(influx, times(1)).run(anyString());
    }

    @Test
    void cacheNeverBypassesScope() throws Exception {
        String to = base.plus(2, ChronoUnit.HOURS).toString();
        mvc.perform(get("/data/v1/telemetry").param("devices", "d3").param("from", base.toString()).param("to", to)
                        .param("every", "1h").with(as("root", "ROLE_ADMIN")))
                .andExpect(status().isOk());
        mvc.perform(get("/data/v1/telemetry").param("devices", "d3").param("from", base.toString()).param("to", to)
                        .param("every", "1h").with(as("ana", "ROLE_USER")))
                .andExpect(status().isNotFound());
    }

    @Test
    void cursorPagesAreNotCached() throws Exception {
        String cursor = new Cursor(base, "d1").encode();
        String to = base.plus(2, ChronoUnit.HOURS).toString();
        for (int i = 0; i < 2; i++) {
            mvc.perform(get("/data/v1/telemetry").param("devices", "d1").param("from", from()).param("to", to)
                            .param("cursor", cursor).with(as("ana", "ROLE_USER")))
                    .andExpect(status().isOk());
        }
        verify(influx, times(2)).run(anyString());
    }

    @Test
    void recentWindowExpiresQuickly() throws Exception {
        for (int i = 0; i < 2; i++) {
            mvc.perform(get("/data/v1/telemetry").param("devices", "d1").param("from", from())
                            .param("to", Instant.now().plusSeconds(30).toString()).param("every", "1h")
                            .with(as("ana", "ROLE_USER")))
                    .andExpect(status().isOk());
            Thread.sleep(150);
        }
        verify(influx, times(2)).run(anyString());
    }

    // A server-stamped point carries a text field; aggregations ignore it and raw rows say where the time came from
    @Test
    void serverStampedPointIsAggregatedAndFlaggedInRaw() throws Exception {
        Containers.serverStampedPoint("d1", base.plus(5, ChronoUnit.MINUTES), Map.of("temp", 9.0));
        mvc.perform(get("/data/v1/telemetry").param("devices", "d1").param("from", base.toString())
                        .param("to", base.plus(2, ChronoUnit.HOURS).toString()).param("every", "1h").param("fn", "mean")
                        .with(as("ana", "ROLE_USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.points", hasSize(2)))
                .andExpect(jsonPath("$.points[0].timeSource").doesNotExist());

        mvc.perform(get("/data/v1/telemetry").param("devices", "d1").param("from", base.toString())
                        .param("to", base.plus(9, ChronoUnit.MINUTES).toString())
                        .with(as("ana", "ROLE_USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.points", hasSize(2)))
                .andExpect(jsonPath("$.points[0].timeSource").doesNotExist())
                .andExpect(jsonPath("$.points[1].readings.temp").value(9.0))
                .andExpect(jsonPath("$.points[1].timeSource").value("server"));
    }
}
