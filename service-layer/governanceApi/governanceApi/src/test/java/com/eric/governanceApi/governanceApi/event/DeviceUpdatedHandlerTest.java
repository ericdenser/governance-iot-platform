package com.eric.governanceApi.governanceApi.event;

import com.eric.governanceApi.governanceApi.device.service.Devices;
import com.eric.governanceApi.governanceApi.command.service.PendingCommands;
import com.eric.governanceApi.governanceApi.firmware.service.FirmwareVersions;
import com.eric.governanceApi.governanceApi.error.service.DeviceErrors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.error.domain.DeviceError;
import com.eric.governanceApi.governanceApi.command.domain.CommandStatus;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.error.domain.ErrorStatus;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareStatus;
import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.error.domain.ErrorRecord;
import com.eric.governanceApi.governanceApi.event.domain.EventRegistry;
import com.eric.governanceApi.governanceApi.firmware.domain.Firmware;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareSensorConfig;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;
import com.eric.governanceApi.governanceApi.sensor.domain.Sensor;
import com.eric.governanceApi.governanceApi.command.repository.CommandRecordRepository;
import com.eric.governanceApi.governanceApi.device.repository.DeviceRepository;
import com.eric.governanceApi.governanceApi.error.repository.ErrorRecordRepository;
import com.eric.governanceApi.governanceApi.event.repository.EventRegistryRepository;
import com.eric.governanceApi.governanceApi.firmware.repository.FirmwareVersionRepository;
import com.eric.governanceApi.governanceApi.event.handler.DeviceUpdatedHandler;
import com.eric.governanceApi.governanceApi.support.Build;
import com.eric.governanceApi.governanceApi.support.Events;

class DeviceUpdatedHandlerTest {

    private final DeviceRepository devices = mock(DeviceRepository.class);
    private final EventRegistryRepository events = mock(EventRegistryRepository.class);
    private final ErrorRecordRepository errors = mock(ErrorRecordRepository.class);
    private final CommandRecordRepository commands = mock(CommandRecordRepository.class);
    private final FirmwareVersionRepository versions = mock(FirmwareVersionRepository.class);
    private final DeviceUpdatedHandler handler = new DeviceUpdatedHandler(new Devices(devices), events, new DeviceErrors(errors), new PendingCommands(commands), new FirmwareVersions(versions));

    private final Firmware fw = Build.firmware("app");
    private final FirmwareVersion v1 = Build.version(fw, "1.0", FirmwareStatus.DEPLOYED, 1);
    private final FirmwareVersion v2 = Build.version(fw, "2.0", FirmwareStatus.STAGED, 0);

    private Device deviceUpdating() {
        Device device = Build.device("dev-1", DeviceStatus.COMMAND_PENDING);
        device.setFirmwareVersion(v1);
        device.setAttemptedFirmwareVersion(v2);
        when(devices.findByDeviceId("dev-1")).thenReturn(Optional.of(device));
        return device;
    }

    private CommandRecord pendingUpdateTo(Device device, FirmwareVersion target) {
        CommandRecord record = Build.pending(device, DeviceCommands.UPDATE, target.getFirmwareVersionId());
        when(commands.findFirstByTargetDevice_DeviceIdAndStatus("dev-1", CommandStatus.PENDING))
            .thenReturn(Optional.of(record));
        when(versions.findByFirmwareVersionId(target.getFirmwareVersionId())).thenReturn(Optional.of(target));
        return record;
    }

    private EventRegistry savedEvent() {
        ArgumentCaptor<EventRegistry> saved = ArgumentCaptor.forClass(EventRegistry.class);
        verify(events).save(saved.capture());
        return saved.getValue();
    }

    @Test
    void movesTheDeviceToTheVersionOfThePendingCommand() {
        Device device = deviceUpdating();
        CommandRecord record = pendingUpdateTo(device, v2);

        handler.process(Events.withVersion("DEVICE_UPDATED", "dev-1", "2.0"));

        assertEquals(DeviceStatus.ACTIVE, device.getStatus());
        assertEquals(v2, device.getFirmwareVersion());
        assertEquals(v1, device.getPreviousFirmwareVersion());
        assertNull(device.getAttemptedFirmwareVersion());
        assertEquals(CommandStatus.COMPLETED_SUCCESS, record.getStatus());
        assertEquals(Events.AT, record.getCompletedAt());
        EventRegistry event = savedEvent();
        assertTrue(event.isCompleted());
        assertEquals("Firmware atualizado para a versão 2.0.", event.getResultMessage());
    }

    @Test
    void countsDeploysAndReleasesTheVersionNoLongerInUse() {
        Device device = deviceUpdating();
        pendingUpdateTo(device, v2);

        handler.process(Events.withVersion("DEVICE_UPDATED", "dev-1", "2.0"));

        assertEquals(0, v1.getDeployCount());
        assertEquals(FirmwareStatus.STAGED, v1.getStatus());
        assertEquals(1, v2.getDeployCount());
        assertEquals(FirmwareStatus.DEPLOYED, v2.getStatus());
    }

    @Test
    void keepsADeprecatedPreviousVersionDeprecated() {
        Device device = deviceUpdating();
        v1.setStatus(FirmwareStatus.DEPRECATED);
        pendingUpdateTo(device, v2);

        handler.process(Events.withVersion("DEVICE_UPDATED", "dev-1", "2.0"));

        assertEquals(FirmwareStatus.DEPRECATED, v1.getStatus());
    }

    @Test
    void resetsSensorStatusToTheSensorsOfTheNewVersion() {
        Device device = deviceUpdating();
        device.getSensorStatus().put("old_sensor", true);
        Sensor sensor = new Sensor();
        sensor.setCode("bmp280");
        FirmwareSensorConfig cfg = new FirmwareSensorConfig();
        cfg.setSensor(sensor);
        v2.getSensorConfigs().add(cfg);
        pendingUpdateTo(device, v2);

        handler.process(Events.withVersion("DEVICE_UPDATED", "dev-1", "2.0"));

        assertEquals(Map.of("bmp280", false), device.getSensorStatus());
    }

    @Test
    void closesTheOpenOtaError() {
        Device device = deviceUpdating();
        pendingUpdateTo(device, v2);
        ErrorRecord otaError = new ErrorRecord();
        when(errors.findFirstByDevice_DeviceIdAndErrorOrderByReportedAtDesc("dev-1", DeviceError.OTA_FAIL))
            .thenReturn(Optional.of(otaError));

        handler.process(Events.withVersion("DEVICE_UPDATED", "dev-1", "2.0"));

        assertEquals(ErrorStatus.FIXED, otaError.getStatus());
        assertEquals(Events.AT, otaError.getFixedAt());
    }

    @Test
    void ignoresTheEventWhenTheDeviceWasNotWaitingForACommand() {
        Device device = deviceUpdating();
        device.setStatus(DeviceStatus.ACTIVE);

        handler.process(Events.withVersion("DEVICE_UPDATED", "dev-1", "2.0"));

        assertEquals(v1, device.getFirmwareVersion());
        assertEquals(1, v1.getDeployCount());
        assertFalse(savedEvent().isCompleted());
    }

    @Test
    void leavesTheDeviceWithoutVersionWhenNoCommandExplainsTheUpdate() {
        Device device = deviceUpdating();
        when(commands.findFirstByTargetDevice_DeviceIdAndStatus("dev-1", CommandStatus.PENDING))
            .thenReturn(Optional.empty());

        handler.process(Events.withVersion("DEVICE_UPDATED", "dev-1", "9.9"));

        assertNull(device.getFirmwareVersion());
        assertEquals(DeviceStatus.COMMAND_PENDING, device.getStatus());
        assertFalse(savedEvent().isCompleted());
    }

    @Test
    void recordsTheEventEvenWhenTheDeviceDoesNotExist() {
        when(devices.findByDeviceId(any())).thenReturn(Optional.empty());

        handler.process(Events.withVersion("DEVICE_UPDATED", "ghost", "2.0"));

        EventRegistry saved = savedEvent();
        assertNull(saved.getDevice());
        assertFalse(saved.isCompleted());
    }
}
