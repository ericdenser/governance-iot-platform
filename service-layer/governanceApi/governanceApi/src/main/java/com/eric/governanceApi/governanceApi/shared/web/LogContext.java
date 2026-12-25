package com.eric.governanceApi.governanceApi.shared.web;

import java.util.Map;

import org.slf4j.MDC;

// Device and command in the log lines written inside the block; what was there before comes back at the end
public final class LogContext implements AutoCloseable {

    private final Map<String, String> before = MDC.getCopyOfContextMap();

    private LogContext() {}

    public static LogContext of(String deviceId) {
        LogContext context = new LogContext();
        MDC.put("device", deviceId);
        return context;
    }

    public static LogContext of(String deviceId, String command) {
        LogContext context = of(deviceId);
        MDC.put("cmd", command);
        return context;
    }

    @Override
    public void close() {
        if (before == null) MDC.clear();
        else MDC.setContextMap(before);
    }
}
