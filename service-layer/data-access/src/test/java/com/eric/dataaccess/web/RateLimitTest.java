package com.eric.dataaccess.web;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URI;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.springframework.test.context.TestPropertySource;

import com.eric.dataaccess.support.Containers;
import com.eric.dataaccess.support.RouteTest;

// One subject cannot flood the service; other subjects are not affected
@TestPropertySource(properties = {"data-access.max-queries-per-second=3", "data-access.max-concurrent-per-sub=1"})
@ExtendWith(OutputCaptureExtension.class)
class RateLimitTest extends RouteTest {

    @BeforeEach
    void seed() {
        Containers.twoFarms();
    }

    @Test
    void fourthRequestInASecondIs429() throws Exception {
        for (int i = 0; i < 3; i++) mvc.perform(get("/data/v1/devices").with(as("rl-ana", "ROLE_USER"))).andExpect(status().isOk());
        mvc.perform(get("/data/v1/devices").with(as("rl-ana", "ROLE_USER")))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(jsonPath("$.error").value("TOO_MANY_REQUESTS"));
    }

    @Test
    void anEncodedPathCountsToo() throws Exception {
        URI encoded = URI.create("/%64ata/v1/devices");
        for (int i = 0; i < 3; i++) mvc.perform(get(encoded).with(as("rl-eva", "ROLE_USER"))).andExpect(status().isOk());
        mvc.perform(get(encoded).with(as("rl-eva", "ROLE_USER"))).andExpect(status().isTooManyRequests());
    }

    @Test
    void refusalsAreAudited(CapturedOutput out) throws Exception {
        for (int i = 0; i < 4; i++) mvc.perform(get("/data/v1/devices").with(as("rl-dan", "ROLE_USER")));
        assertTrue(out.getOut().contains("data_access sub=rl-dan route=/data/v1/devices") && out.getOut().contains("status=429"), out.getOut());
    }

    @Test
    void limitIsPerSub() throws Exception {
        for (int i = 0; i < 4; i++) mvc.perform(get("/data/v1/devices").with(as("rl-bia", "ROLE_USER")));
        mvc.perform(get("/data/v1/devices").with(as("rl-bob", "ROLE_USER"))).andExpect(status().isOk());
    }

    @Test
    void concurrentLimitIsReleased() throws Exception {
        mvc.perform(get("/data/v1/devices/d3/latest").with(as("rl-cid", "ROLE_USER"))).andExpect(status().isNotFound());
        mvc.perform(get("/data/v1/devices").with(as("rl-cid", "ROLE_USER"))).andExpect(status().isOk());
    }
}
