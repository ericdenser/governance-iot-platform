package com.eric.dataaccess.device;

import static org.hamcrest.Matchers.anEmptyMap;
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

// Last value of every metric of one device, only inside the caller's scope
class LatestRouteTest extends RouteTest {

    @BeforeEach
    void seed() {
        Containers.twoFarms();
        Containers.clearInflux();
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        Containers.point("d1", now.minus(2, ChronoUnit.HOURS), Map.of("temp", 21.5));
        Containers.point("d1", now.minus(1, ChronoUnit.HOURS), Map.of("temp", 22.0, "rssi", -60.0));
        Containers.point("d3", now.minus(1, ChronoUnit.HOURS), Map.of("temp", 30.0));
    }

    @Test
    void latestReturnsLastValuePerField() throws Exception {
        mvc.perform(get("/data/v1/devices/d1/latest").with(as("ana", "ROLE_USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deviceId").value("d1"))
                .andExpect(jsonPath("$.metrics.temp.value").value(22.0))
                .andExpect(jsonPath("$.metrics.rssi.value").value(-60.0));
    }

    @Test
    void latestOutsideScopeIs404() throws Exception {
        mvc.perform(get("/data/v1/devices/d3/latest").with(as("ana", "ROLE_USER")))
                .andExpect(status().isNotFound());
    }

    @Test
    void deviceWithoutDataGetsEmptyMetrics() throws Exception {
        mvc.perform(get("/data/v1/devices/d2/latest").with(as("ana", "ROLE_USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.metrics", anEmptyMap()));
    }
}
