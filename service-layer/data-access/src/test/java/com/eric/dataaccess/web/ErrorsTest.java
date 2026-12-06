package com.eric.dataaccess.web;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import com.eric.dataaccess.scope.AccessScope;
import com.eric.dataaccess.support.Containers;
import com.eric.dataaccess.support.RouteTest;

import jakarta.servlet.DispatcherType;

// Infrastructure trouble reads as "try again", never as "access denied"
class ErrorsTest extends RouteTest {

    @MockitoSpyBean
    AccessScope scope;

    @Test
    void redisDownIs503() throws Exception {
        doThrow(new RedisConnectionFailureException("down")).when(scope).visibleDevices(any());
        mvc.perform(get("/data/v1/devices").with(as("ana", "ROLE_USER")))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value("UNAVAILABLE"));
    }

    @Test
    void unknownRouteIs404() throws Exception {
        Containers.twoFarms();
        mvc.perform(get("/data/v1/nothing-here").with(as("ana", "ROLE_USER")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"));
    }

    @Test
    void errorDispatchIsNotForbidden() throws Exception {
        mvc.perform(get("/error").with(r -> {
                    r.setDispatcherType(DispatcherType.ERROR);
                    r.setAttribute("jakarta.servlet.error.status_code", 503);
                    return r;
                }))
                .andExpect(status().is(503));
    }
}
