package com.eric.agentmqtt.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.eric.agent.proto.DeviceError;
import com.eric.agent.proto.DeviceTelemetry;
import com.eric.agent.proto.SensorReading;
import com.eric.agentmqtt.model.ErrorDTO;
import com.eric.agentmqtt.model.TelemetryDTO;

// The broker ACL only proves who owns the topic, so the topic decides which device a message belongs to
@ExtendWith(OutputCaptureExtension.class)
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

    // The MQTT ack goes out only if handle returns: a Redis failure must reach Paho so the broker redelivers
    @Test
    void streamFailureIsNotSwallowed() {
        doThrow(new StreamPublishException("stream:telemetry", new RuntimeException("redis down")))
            .when(telemetry).forwardTelemetryToDataLogger(any());
        assertThrows(StreamPublishException.class, () -> handler.handle("telemetry/" + MINE, telemetryOf(MINE)));
    }

    @Test
    void undecodablePayloadIsDropped() {
        handler.handle("telemetry/" + MINE, new byte[]{(byte) 0xff, 0x01, 0x02});
        verify(telemetry, never()).forwardTelemetryToDataLogger(any());
    }

    // Garbage from a device is one line; an error of ours keeps the line of code and is not blamed on the message
    @Test
    void onlyAnUnexpectedErrorCarriesAStackTrace(CapturedOutput out) {
        handler.handle("telemetry/" + MINE, new byte[]{(byte) 0xff, 0x01, 0x02});
        assertTrue(out.getOut().contains("Mensagem ilegível"), out.getOut());
        assertFalse(out.getOut().contains("\tat "), out.getOut());

        doThrow(new IllegalArgumentException("a bug")).when(telemetry).forwardTelemetryToDataLogger(any());
        handler.handle("telemetry/" + MINE, telemetryOf(MINE));
        assertTrue(out.getOut().contains("IllegalArgumentException: a bug"), out.getOut());
        assertTrue(out.getOut().contains("\tat "), out.getOut());
    }

    private TelemetryDTO forwarded(DeviceTelemetry.Builder b) {
        handler.handle("telemetry/" + MINE, b.setDeviceId(MINE)
            .addReadings(SensorReading.newBuilder().setKey("t").setValue(1f)).build().toByteArray());
        ArgumentCaptor<TelemetryDTO> dto = ArgumentCaptor.forClass(TelemetryDTO.class);
        verify(telemetry).forwardTelemetryToDataLogger(dto.capture());
        return dto.getValue();
    }

    // The reading time comes from the device; 12:40 stays 12:40 even if it arrives at 13:00
    @Test
    void millisecondTimeFromTheDeviceIsKept() {
        Instant measured = Instant.now().minusSeconds(1200).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        TelemetryDTO dto = forwarded(DeviceTelemetry.newBuilder().setTimestampMs(measured.toEpochMilli())
            .setTimestamp(measured.getEpochSecond()));
        assertEquals(measured, dto.deviceTimestamp());
        assertEquals("device", dto.timeSource());
    }

    // Firmware in the field still sends seconds only
    @Test
    void secondsFromOlderFirmwareAreKept() {
        long s = Instant.now().minusSeconds(600).getEpochSecond();
        TelemetryDTO dto = forwarded(DeviceTelemetry.newBuilder().setTimestamp(s));
        assertEquals(Instant.ofEpochSecond(s), dto.deviceTimestamp());
        assertEquals("device", dto.timeSource());
    }

    @Test
    void noTimeIsStampedByTheServerAndMarked() {
        Instant before = Instant.now();
        TelemetryDTO dto = forwarded(DeviceTelemetry.newBuilder());
        assertEquals("server", dto.timeSource());
        assertTrue(!dto.deviceTimestamp().isBefore(before));
    }

    // Uptime since 1970 and a clock far ahead are not a device time
    @Test
    void clockNotSetIsStampedByTheServer() {
        assertEquals("server", forwarded(DeviceTelemetry.newBuilder().setTimestamp(3600)).timeSource());
    }

    @Test
    void clockHoursAheadIsStampedByTheServer() {
        long ahead = Instant.now().plusSeconds(3 * 3600).getEpochSecond();
        assertEquals("server", forwarded(DeviceTelemetry.newBuilder().setTimestamp(ahead)).timeSource());
    }

    // No clock but buffered: the device says how old the reading is, so a burst is not stamped all at once
    @Test
    void noClockUsesTheAgeTheDeviceReports() {
        Instant before = Instant.now();
        TelemetryDTO dto = forwarded(DeviceTelemetry.newBuilder().setAgeMs(600_000));
        assertEquals("server", dto.timeSource());
        long ago = java.time.Duration.between(dto.deviceTimestamp(), before).toMillis();
        assertTrue(ago >= 599_000 && ago <= 601_000, "about 10 min before arrival, was " + ago + " ms");
    }

    static byte[] readingAt(long ms) {
        return DeviceTelemetry.newBuilder().setDeviceId(MINE).setTimestampMs(ms)
            .addReadings(SensorReading.newBuilder().setKey("temp_c").setValue(21.5f)).build().toByteArray();
    }

    static final long NOW_MS = Instant.now().toEpochMilli();

    // The device resends when the PUBACK is lost: the same reading must reach the stream only once
    @Test
    void sameReadingSentTwiceIsForwardedOnce() {
        handler.handle("telemetry/" + MINE, readingAt(NOW_MS));
        handler.handle("telemetry/" + MINE, readingAt(NOW_MS));
        handler.handle("telemetry/" + MINE, readingAt(NOW_MS + 1000));
        verify(telemetry, times(2)).forwardTelemetryToDataLogger(any());
    }

    // A reading whose XADD failed comes back from the broker and must not be taken for a duplicate
    @Test
    void readingRedeliveredAfterAFailedXaddIsForwarded() {
        doThrow(new StreamPublishException("stream:telemetry", new RuntimeException("redis down")))
            .doNothing().when(telemetry).forwardTelemetryToDataLogger(any());
        assertThrows(StreamPublishException.class, () -> handler.handle("telemetry/" + MINE, readingAt(NOW_MS)));
        handler.handle("telemetry/" + MINE, readingAt(NOW_MS));
        verify(telemetry, times(2)).forwardTelemetryToDataLogger(any());
    }

    @Test
    void sameTimeFromAnotherDeviceIsNotADuplicate() {
        handler.handle("telemetry/" + MINE, readingAt(NOW_MS));
        handler.handle("telemetry/" + OTHER, DeviceTelemetry.newBuilder().setTimestampMs(NOW_MS)
            .addReadings(SensorReading.newBuilder().setKey("temp_c").setValue(21.5f)).build().toByteArray());
        verify(telemetry, times(2)).forwardTelemetryToDataLogger(any());
    }

    // One line a minute with the totals; silence is reported once, not every minute
    @Test
    @org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
    void theMinuteIsSummedUpInOneLine(org.springframework.boot.test.system.CapturedOutput out) {
        java.util.concurrent.atomic.AtomicReference<String> trace = new java.util.concurrent.atomic.AtomicReference<>();
        org.mockito.Mockito.doAnswer(call -> {
            trace.set(org.slf4j.MDC.get("trace") + " " + org.slf4j.MDC.get("device"));
            return null;
        }).when(telemetry).forwardTelemetryToDataLogger(any());
        handler.handle("telemetry/" + MINE, telemetryOf(MINE));
        handler.handle("telemetry/" + MINE, telemetryOf(OTHER));
        handler.handle("status/" + MINE, new byte[] { 1, 2, 3 });
        assertTrue(trace.get().matches("[0-9a-f]{12} " + MINE), trace.get());
        handler.summary();
        handler.summary();
        handler.summary();
        assertTrue(out.getOut().contains("Último minuto: 1 telemetrias, 0 status, 0 erros, 0 repetidas, 2 descartadas"), out.getOut());
        assertEquals(2, out.getOut().split("Nenhuma mensagem de device no último minuto", -1).length, out.getOut());
    }
}
