package com.eric.eventhandler.event_handler.service;

import org.slf4j.MDC;
import org.springframework.data.redis.connection.stream.MapRecord;

// The id the agent-mqtt gave the message, and its device, in every log line written while it is processed
final class MessageLog {

    private MessageLog() {}

    static void with(MapRecord<String, String, String> record, Runnable work) {
        MDC.put("trace", record.getValue().get("trace"));
        MDC.put("device", record.getValue().get("deviceId"));
        try {
            work.run();
        } finally {
            MDC.clear();
        }
    }
}
