package com.eric.eventhandler.event_handler.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.eric.eventhandler.event_handler.enums.DeviceState;
import com.eric.eventhandler.event_handler.enums.EventType;
import com.eric.eventhandler.event_handler.model.dto.StatusDTO;
import com.eric.eventhandler.event_handler.model.entity.DeviceEvent;
import com.eric.eventhandler.event_handler.model.entity.DeviceSnapshot;
import com.eric.eventhandler.event_handler.repository.SnapshotRepository;

// A boot reports no sensors until they are discovered: that is not "all sensors gone"
class SensorMemoryTest {

    private final Map<String, DeviceSnapshot> table = new HashMap<>();
    private final SnapshotRepository snapshots = mock(SnapshotRepository.class);
    private TransitionDetector detector;

    @BeforeEach
    void emptyTable() {
        when(snapshots.findById(any())).thenAnswer(c -> Optional.ofNullable(table.get(c.<String>getArgument(0))));
        when(snapshots.save(any())).thenAnswer(c -> {
            DeviceSnapshot s = c.getArgument(0);
            table.put(s.getDeviceId(), s);
            return s;
        });
        detector = new TransitionDetector(snapshots);
    }

    private DeviceEvent report(DeviceState state, String sensors) {
        StatusDTO dto = new StatusDTO("dev-1", "mac", "1.0", "lab", state, null, Instant.now(), sensors);
        DeviceEvent event = detector.detect(dto);
        detector.remember(dto);
        return event;
    }

    @Test
    void sensorThatDidNotComeBackAfterARebootIsReportedAsRemoved() {
        report(DeviceState.OPERATIONAL, "aht25,gps");
        report(DeviceState.BOOT_AUDIT, "");

        DeviceEvent event = report(DeviceState.OPERATIONAL, "gps");

        assertNotNull(event);
        assertEquals(EventType.DEVICE_SENSOR_STATUS_CHANGED, event.getEventType());
        assertEquals(List.of("aht25"), event.getDetails().get("removed"));
        assertEquals(List.of(), event.getDetails().get("added"));
    }

    @Test
    void rebootWithTheSameSensorsIsNotAChange() {
        report(DeviceState.OPERATIONAL, "aht25,gps");
        report(DeviceState.BOOT_AUDIT, null);

        assertNull(report(DeviceState.OPERATIONAL, "aht25,gps"));
    }

    @Test
    void theLastKnownSensorsSurviveARestartOfThisService() {
        report(DeviceState.OPERATIONAL, "aht25,gps");
        report(DeviceState.BOOT_AUDIT, "");
        detector = new TransitionDetector(snapshots);

        assertEquals(List.of("aht25"), report(DeviceState.OPERATIONAL, "gps").getDetails().get("removed"));
    }

    @Test
    void operationalWithoutSensorsMeansTheyAreAllGone() {
        report(DeviceState.OPERATIONAL, "aht25,gps");

        assertEquals(List.of("aht25", "gps"), report(DeviceState.OPERATIONAL, "").getDetails().get("removed"));
    }

    // The platform resets the sensors of a device when its version changes, so it always needs the list again
    @Test
    void theFirstReportOfAnotherVersionIsAlwaysSentEvenWithTheSameSensors() {
        for (DeviceState change : List.of(DeviceState.OTA_SUCCESSFUL, DeviceState.FIRMWARE_ROLLBACK)) {
            report(DeviceState.OPERATIONAL, "aht25,gps");
            report(change, "");

            DeviceEvent event = report(DeviceState.OPERATIONAL, "aht25,gps");
            assertNotNull(event);
            assertEquals(List.of(), event.getDetails().get("added"));
            assertEquals(List.of(), event.getDetails().get("removed"));
            assertNull(report(DeviceState.OPERATIONAL, "aht25,gps"));
        }
    }

    @Test
    void sensorLostInAnUpdateIsReportedAsRemoved() {
        report(DeviceState.OPERATIONAL, "aht25,gps");
        report(DeviceState.OTA_SUCCESSFUL, "");

        assertEquals(List.of("aht25"), report(DeviceState.OPERATIONAL, "gps").getDetails().get("removed"));
    }
}
