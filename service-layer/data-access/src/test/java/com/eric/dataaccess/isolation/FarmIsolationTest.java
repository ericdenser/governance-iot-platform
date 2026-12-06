package com.eric.dataaccess.isolation;

import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.eric.dataaccess.support.Containers;
import com.eric.dataaccess.support.RouteTest;
import com.eric.dataaccess.telemetry.Cursor;

// Sale requirement: a farm never reads another farm's data, however the request is manipulated
class FarmIsolationTest extends RouteTest {

    static Instant base;

    @BeforeEach
    void seed() {
        Containers.flush();
        Containers.device("d1", false, "g1");
        Containers.device("d3", false, "g2");
        Containers.device("d4", false, "g1", "g2");
        Containers.sub("f1", "d1", "d4");
        Containers.sub("f2", "d3", "d4");
        Containers.sub("svc2", "d3", "d4");
        Containers.bumpVersion();
        Containers.clearInflux();
        base = Instant.now().truncatedTo(ChronoUnit.HOURS).minus(5, ChronoUnit.HOURS);
        for (int i = 0; i < 3; i++) {
            Instant t = base.plus(i, ChronoUnit.MINUTES);
            Containers.point("d1", t, Map.of("temp", 1.0));
            Containers.point("d3", t, Map.of("temp", 3.0));
        }
    }

    private static String from() {
        return base.minus(1, ChronoUnit.HOURS).toString();
    }

    @Test
    void farm1ListsNothingOfFarm2() throws Exception {
        mvc.perform(get("/data/v1/devices").with(as("f1", "ROLE_USER")))
                .andExpect(jsonPath("$[*].deviceId", not(hasItem("d3"))));
    }

    @Test
    void farm1CannotReadFarm2Latest() throws Exception {
        mvc.perform(get("/data/v1/devices/d3/latest").with(as("f1", "ROLE_USER"))).andExpect(status().isNotFound());
    }

    @Test
    void farm1CannotMixFarm2IntoAList() throws Exception {
        mvc.perform(get("/data/v1/telemetry").param("devices", "d1,d3").param("from", from()).param("to", Instant.now().toString())
                        .with(as("f1", "ROLE_USER")))
                .andExpect(status().isNotFound());
        mvc.perform(get("/data/v1/telemetry").param("devices", "d1,d3").param("from", from()).param("to", Instant.now().toString())
                        .param("every", "1h").with(as("f1", "ROLE_USER")))
                .andExpect(status().isNotFound());
    }

    @Test
    void farm1CannotUseFarm2Group() throws Exception {
        mvc.perform(get("/data/v1/devices").param("group", "g2").with(as("f1", "ROLE_USER")))
                .andExpect(jsonPath("$[*].deviceId", everyItem(is("d4"))));
        mvc.perform(get("/data/v1/telemetry").param("group", "g2").param("from", from()).param("to", Instant.now().toString())
                        .with(as("f1", "ROLE_USER")))
                .andExpect(jsonPath("$.points[*].deviceId", everyItem(is("d4"))));
        mvc.perform(get("/data/v1/telemetry").param("group", "g2").param("devices", "d3").param("from", from())
                        .param("to", Instant.now().toString()).with(as("f1", "ROLE_USER")))
                .andExpect(status().isNotFound());
    }

    @Test
    void forgedCursorDoesNotWidenScope() throws Exception {
        String forged = new Cursor(base.minus(1, ChronoUnit.MINUTES), "d3").encode();
        mvc.perform(get("/data/v1/telemetry").param("devices", "d1").param("from", from()).param("to", Instant.now().toString())
                        .param("cursor", forged).with(as("f1", "ROLE_USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.points[*].deviceId", everyItem(is("d1"))));
    }

    @Test
    void unknownDeviceLooksLikeForeign() throws Exception {
        String foreign = mvc.perform(get("/data/v1/devices/d3/latest").with(as("f1", "ROLE_USER")))
                .andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();
        String unknown = mvc.perform(get("/data/v1/devices/7c2b3f0e-0000-4000-8000-000000000000/latest").with(as("f1", "ROLE_USER")))
                .andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();
        assertEquals(foreign, unknown);
    }

    @Test
    void sharedDeviceIsVisibleToBoth() throws Exception {
        mvc.perform(get("/data/v1/devices").with(as("f1", "ROLE_USER"))).andExpect(jsonPath("$[*].deviceId", hasItem("d4")));
        mvc.perform(get("/data/v1/devices").with(as("f2", "ROLE_USER"))).andExpect(jsonPath("$[*].deviceId", hasItem("d4")));
    }

    @Test
    void dataClientOfFarm2SeesOnlyFarm2() throws Exception {
        mvc.perform(get("/data/v1/devices").with(as("svc2", "ROLE_DATA_READER")))
                .andExpect(jsonPath("$[*].deviceId", containsInAnyOrder("d3", "d4")));
        mvc.perform(get("/data/v1/devices/d1/latest").with(as("svc2", "ROLE_DATA_READER"))).andExpect(status().isNotFound());
    }
}
