package com.eric.governanceApi.governanceApi;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

// Text that came from outside cannot start a log line of its own
@ExtendWith(OutputCaptureExtension.class)
class LogForgeryTest {

    private static final String FORGED = "2026-01-01T00:00:00.000Z  INFO 1 --- forged";

    static class Empty {
    }

    @Test
    void aLineBreakInTheTextIsIndented(CapturedOutput out) {
        try (var app = new SpringApplicationBuilder(Empty.class).web(WebApplicationType.NONE).run()) {
            var log = LoggerFactory.getLogger("forgery");
            log.warn("name {}", "a\n" + FORGED + "\r" + FORGED + "\r\n" + FORGED);
            org.slf4j.MDC.put("trace", "abc");
            org.slf4j.MDC.put("device", "d\n2026");
            log.warn("with context");
            org.slf4j.MDC.clear();
            log.error("failed", new IllegalStateException("b\n" + FORGED));
        }
        assertTrue(out.getOut().contains("name a\n    | " + FORGED + "\n    | " + FORGED + "\n    | " + FORGED), out.getOut());
        assertTrue(out.getOut().contains("IllegalStateException: b\n    | " + FORGED), out.getOut());
        assertTrue(out.getOut().contains("\tat "), "the stack trace is still there");
        assertTrue(out.getOut().contains("-03:00  WARN trace=abc device=d 2026 forgery : with context"), out.getOut());
        assertTrue(out.getOut().contains(" WARN forgery : name a"), "no empty fields when there is no context");
        for (String line : out.getOut().split("[\r\n]+")) assertFalse(line.startsWith(FORGED), line);
    }
}
