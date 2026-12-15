package com.eric.eventhandler.event_handler.model.entity;

import lombok.AllArgsConstructor;
import lombok.NoArgsConstructor;
import lombok.Builder;
import lombok.Data;

import java.time.Instant;
import java.util.Map;
import com.eric.eventhandler.event_handler.enums.DeviceState;
import com.eric.eventhandler.event_handler.enums.EventType;
import com.eric.eventhandler.event_handler.model.dto.StatusDTO;

import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;

//Payload enviado via webhook para o MDM.
@Data
@Builder
// the outbox (EventLog.payload) is read back by the retry scheduler: Jackson needs these
@NoArgsConstructor
@AllArgsConstructor
public class DeviceEvent {

    @Enumerated(EnumType.STRING)
    private EventType eventType;

    private String deviceId;

    @Enumerated(EnumType.STRING)
    private DeviceState previousStatus;

    @Enumerated(EnumType.STRING)
    private DeviceState newStatus;

    private StatusDTO deviceInfo;

    // Dados extras de eventos que nao vem de status (ex: health por telemetria)
    private Map<String, Object> details;

    private Instant timestamp;
}