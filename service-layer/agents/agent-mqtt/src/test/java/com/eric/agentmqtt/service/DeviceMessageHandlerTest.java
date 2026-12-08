package com.eric.agentmqtt.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.eric.agent.proto.DeviceError;
import com.eric.agent.proto.DeviceTelemetry;
import com.eric.agent.proto.SensorReading;
import com.eric.agentmqtt.model.ErrorDTO;
import com.eric.agentmqtt.model.TelemetryDTO;

// The broker ACL only proves who owns the topic, so the topic decides which device a message belongs to
class DeviceMessageHandlerTest {

    static final String MINE = "11111111-1111-1111-1111-111111111111";
    static final String OTHER = "22222222-2222-2222-2222-222222222222";

    final StatusForwardingService status = mock(StatusForwardingService.class);
    final ErrorForwardingService errors = mock(ErrorForwardingService.class);
    final TelemetryForwardingService telemetry = mock(TelemetryForwardingService.class);
    final DeviceMessageHandler handler = new DeviceMessageHandler(status, errors, telemetry);

    static byte[] telemetryOf(String deviceId) {
        return DeviceTelemetry.newBuilder().setDeviceId(deviceId)
            .addReadings(SensorReading.newBuilder().setKey("temp_c").setValue(21.5f)).build().toByteArray();
    }

    @Test
    void telemetryBelongsToTheTopicsDevice() {
        handler.handle("telemetry/" + MINE, telemetryOf(MINE));
        ArgumentCaptor<TelemetryDTO> dto = ArgumentCaptor.forClass(TelemetryDTO.class);
        verify(telemetry).forwardTelemetryToDataLogger(dto.capture());
        assertEquals(MINE, dto.getValue().deviceId());
    }

    @Test
    void telemetryClaimingAnotherDeviceIsDropped() {
        handler.handle("telemetry/" + MINE, telemetryOf(OTHER));
        verify(telemetry, never()).forwardTelemetryToDataLogger(any());
    }

    @Test
    void telemetryWithoutIdInPayloadUsesTheTopic() {
        handler.handle("telemetry/" + MINE, telemetryOf(""));
        ArgumentCaptor<TelemetryDTO> dto = ArgumentCaptor.forClass(TelemetryDTO.class);
        verify(telemetry).forwardTelemetryToDataLogger(dto.capture());
        assertEquals(MINE, dto.getValue().deviceId());
    }

    @Test
    void errorClaimingAnotherDeviceIsDropped() {
        handler.handle("error/" + MINE, DeviceError.newBuilder().setDeviceId(OTHER).setErrorMsg("x").build().toByteArray());
        verify(errors, never()).fowardErrorToEventHandler(any());

        handler.handle("error/" + MINE, DeviceError.newBuilder().setDeviceId(MINE).setErrorMsg("x").build().toByteArray());
        ArgumentCaptor<ErrorDTO> dto = ArgumentCaptor.forClass(ErrorDTO.class);
        verify(errors).fowardErrorToEventHandler(dto.capture());
        assertEquals(MINE, dto.getValue().device_id());
    }
}
