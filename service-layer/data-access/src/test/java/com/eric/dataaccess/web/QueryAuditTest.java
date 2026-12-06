package com.eric.dataaccess.web;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.eric.dataaccess.support.Containers;
import com.eric.dataaccess.support.RouteTest;

// Every data query leaves one line saying who asked for what
@ExtendWith(OutputCaptureExtension.class)
class QueryAuditTest extends RouteTest {

    @Test
    void eachQueryIsLogged(CapturedOutput out) throws Exception {
        Containers.twoFarms();
        mvc.perform(get("/data/v1/telemetry").param("devices", "d1")
                .param("from", Instant.now().minusSeconds(3600).toString()).param("to", Instant.now().toString())
                .with(as("ana", "ROLE_USER")));

        assertTrue(out.getOut().contains("data_access sub=ana route=/data/v1/telemetry"), out.getOut());
        assertTrue(out.getOut().contains("points=0"), out.getOut());
        assertTrue(out.getOut().contains("status=200"), out.getOut());
    }
}
