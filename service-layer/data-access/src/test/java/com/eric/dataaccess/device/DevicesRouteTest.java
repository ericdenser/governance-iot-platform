package com.eric.dataaccess.device;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.eric.dataaccess.support.Containers;
import com.eric.dataaccess.support.RouteTest;

// The device list joins the projection (who sees what) with the live hot state
class DevicesRouteTest extends RouteTest {

    @BeforeEach
    void seed() {
        Containers.twoFarms();
        Containers.device("d2", true, "g1");
        Containers.redis().opsForHash().putAll("device:d1:last", Map.of(
                "status", "ACTIVE", "last_seen", String.valueOf(System.currentTimeMillis()),
                "latitude", "-23.5", "longitude", "-46.6", "health", "OK"));
        Containers.bumpVersion();
    }

    @Test
    void userGetsHerDevicesSortedByName() throws Exception {
        mvc.perform(get("/data/v1/devices").with(as("ana", "ROLE_USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].deviceId", contains("d1", "d2")));
    }

    @Test
    void revokedDeviceStaysVisible() throws Exception {
        mvc.perform(get("/data/v1/devices").with(as("ana", "ROLE_USER")))
                .andExpect(jsonPath("$[1].deviceId").value("d2"))
                .andExpect(jsonPath("$[1].status").value("REVOKED"))
                .andExpect(jsonPath("$[1].online").value(false));
    }

    @Test
    void liveFieldsComeFromHotState() throws Exception {
        mvc.perform(get("/data/v1/devices").with(as("ana", "ROLE_USER")))
                .andExpect(jsonPath("$[0].online").value(true))
                .andExpect(jsonPath("$[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$[0].lastSeen", notNullValue()))
                .andExpect(jsonPath("$[0].lat").value(-23.5))
                .andExpect(jsonPath("$[0].groups", contains("g1")))
                .andExpect(jsonPath("$[0].chip").value("ESP32_S3"));
    }

    @Test
    void groupFilterInsideScope() throws Exception {
        mvc.perform(get("/data/v1/devices").param("group", "g1").with(as("ana", "ROLE_USER")))
                .andExpect(jsonPath("$[*].deviceId", contains("d1", "d2")));
    }

    @Test
    void groupFilterOutsideScopeIs404() throws Exception {
        mvc.perform(get("/data/v1/devices").param("group", "g2").with(as("ana", "ROLE_USER")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"));
    }

    @Test
    void userWithoutGroupsGetsEmptyList() throws Exception {
        mvc.perform(get("/data/v1/devices").with(as("ghost", "ROLE_USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", empty()));
    }

    @Test
    void adminSeesAll() throws Exception {
        mvc.perform(get("/data/v1/devices").with(as("root", "ROLE_ADMIN")))
                .andExpect(jsonPath("$[*].deviceId", contains("d1", "d2", "d3")));
    }
}
