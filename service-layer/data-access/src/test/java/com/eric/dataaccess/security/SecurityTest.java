package com.eric.dataaccess.security;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import com.eric.dataaccess.support.RouteTest;

// Only platform tokens with an accepted role reach the data routes
class SecurityTest extends RouteTest {

    @Test
    void noTokenIs401() throws Exception {
        mvc.perform(get("/data/v1/devices")).andExpect(status().isUnauthorized());
    }

    @Test
    void tokenWithoutAcceptedRoleIs403() throws Exception {
        mvc.perform(get("/data/v1/devices").with(jwt().authorities(new SimpleGrantedAuthority("ROLE_DEVICE"))))
                .andExpect(status().isForbidden());
    }

    @Test
    void dataReaderIsAccepted() throws Exception {
        mvc.perform(get("/data/v1/devices").with(as("svc", "ROLE_DATA_READER"))).andExpect(status().isOk());
    }

    @Test
    void userIsAccepted() throws Exception {
        mvc.perform(get("/data/v1/devices").with(as("ana", "ROLE_USER"))).andExpect(status().isOk());
    }

    @Test
    void healthIsOpen() throws Exception {
        mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
    }
}
