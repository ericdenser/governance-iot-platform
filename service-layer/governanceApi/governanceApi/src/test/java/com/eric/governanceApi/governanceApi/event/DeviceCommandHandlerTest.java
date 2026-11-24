package com.eric.governanceApi.governanceApi.event;

import com.eric.governanceApi.governanceApi.device.service.Devices;
import com.eric.governanceApi.governanceApi.command.service.PendingCommands;
import com.eric.governanceApi.governanceApi.firmware.service.FirmwareVersions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.command.domain.CommandStatus;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareStatus;
import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.event.domain.EventRegistry;
import com.eric.governanceApi.governanceApi.firmware.domain.Firmware;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;
import com.eric.governanceApi.governanceApi.command.repository.CommandRecordRepository;
import com.eric.governanceApi.governanceApi.device.repository.DeviceRepository;
import com.eric.governanceApi.governanceApi.event.repository.EventRegistryRepository;
import com.eric.governanceApi.governanceApi.firmware.repository.FirmwareVersionRepository;
import com.eric.governanceApi.governanceApi.event.handler.DeviceCommandHandler;
import com.eric.governanceApi.governanceApi.support.Build;
import com.eric.governanceApi.governanceApi.support.Events;

class DeviceCommandHandlerTest {

    private final DeviceRepository devices = mock(DeviceRepository.class);
    private final EventRegistryRepository events = mock(EventRegistryRepository.class);
    private final FirmwareVersionRepository versions = mock(FirmwareVersionRepository.class);
    private final CommandRecordRepository commands = mock(CommandRecordRepository.class);
    private final DeviceCommandHandler handler = new DeviceCommandHandler(new Devices(devices), events, new FirmwareVersions(versions), new PendingCommands(commands));

    private final Firmware fw = Build.firmware("app");
    private final FirmwareVersion v1 = Build.version(fw, "1.0", FirmwareStatus.STAGED, 0);
    private final FirmwareVersion v2 = Build.version(fw, "2.0", FirmwareStatus.DEPLOYED, 1);

    private Device waitingDevice() {
        Device device = Build.device("dev-1", DeviceStatus.COMMAND_PENDING);
        device.setFirmwareVersion(v2);
        device.setPreviousFirmwareVersion(v1);
        when(devices.findByDeviceId("dev-1")).thenReturn(Optional.of(device));
        return device;
    }

    private CommandRecord pending(Device device, DeviceCommands type) {
        CommandRecord record = Build.pending(device, type, null);
        when(commands.findFirstByTargetDevice_DeviceIdAndStatus("dev-1", CommandStatus.PENDING))
            .thenReturn(Optional.of(record));
        return record;
    }

    private EventRegistry savedEvent() {
        ArgumentCaptor<EventRegistry> saved = ArgumentCaptor.forClass(EventRegistry.class);
        verify(events).save(saved.capture());
        return saved.getValue();
    }

    @Test
    void completesARebootAndFreesTheDevice() {
        Device device = waitingDevice();
        CommandRecord record = pending(device, DeviceCommands.REBOOT);

        handler.process(Events.withVersion("DEVICE_COMMAND_COMPLETE", "dev-1", "2.0"));

        assertEquals(DeviceStatus.ACTIVE, device.getStatus());
        assertEquals(CommandStatus.COMPLETED_SUCCESS, record.getStatus());
        assertEquals(v2, device.getFirmwareVersion());
        assertTrue(savedEvent().isCompleted());
    }

    @Test
    void commandedRollbackReturnsToThePreviousVersion() {
        Device device = waitingDevice();
        pending(device, DeviceCommands.FIRMWARE_ROLLBACK);

        handler.process(Events.withVersion("DEVICE_COMMAND_COMPLETE", "dev-1", "1.0"));

        assertEquals(v1, device.getFirmwareVersion());
        assertNull(device.getPreviousFirmwareVersion());
        assertEquals(0, v2.getDeployCount());
        assertEquals(FirmwareStatus.STAGED, v2.getStatus());
        assertEquals(1, v1.getDeployCount());
        assertEquals(FirmwareStatus.DEPLOYED, v1.getStatus());
    }

    @Test
    void commandedRollbackFindsTheReportedVersionWhenItIsNotThePreviousOne() {
        Device device = waitingDevice();
        FirmwareVersion v05 = Build.version(fw, "0.5", FirmwareStatus.STAGED, 0);
        when(versions.findByFirmware_FirmwareIdAndVersion(fw.getFirmwareId(), "0.5")).thenReturn(Optional.of(v05));
        pending(device, DeviceCommands.FIRMWARE_ROLLBACK);

        handler.process(Events.withVersion("DEVICE_COMMAND_COMPLETE", "dev-1", "0.5"));

        assertEquals(v05, device.getFirmwareVersion());
    }

    @Test
    void commandedRollbackToAnUnknownVersionLeavesTheDeviceWithoutVersion() {
        Device device = waitingDevice();
        when(versions.findByFirmware_FirmwareIdAndVersion(any(), any())).thenReturn(Optional.empty());
        pending(device, DeviceCommands.FIRMWARE_ROLLBACK);

        handler.process(Events.withVersion("DEVICE_COMMAND_COMPLETE", "dev-1", "7.7"));

        assertNull(device.getFirmwareVersion());
    }

    @Test
    void rollbackDoesNotReviveADeprecatedVersionStatus() {
        Device device = waitingDevice();
        v1.setStatus(FirmwareStatus.DEPRECATED);
        pending(device, DeviceCommands.FIRMWARE_ROLLBACK);

        handler.process(Events.withVersion("DEVICE_COMMAND_COMPLETE", "dev-1", "1.0"));

        assertEquals(v1, device.getFirmwareVersion());
        assertEquals(FirmwareStatus.DEPRECATED, v1.getStatus());
    }

    @Test
    void ignoresTheEventWhenTheDeviceWasNotWaitingForACommand() {
        Device device = waitingDevice();
        device.setStatus(DeviceStatus.ACTIVE);

        handler.process(Events.withVersion("DEVICE_COMMAND_COMPLETE", "dev-1", "2.0"));

        assertFalse(savedEvent().isCompleted());
        verify(commands, never()).findFirstByTargetDevice_DeviceIdAndStatus(any(), any());
    }

    @Test
    void freesTheDeviceEvenWithoutAPendingCommand() {
        Device device = waitingDevice();
        when(commands.findFirstByTargetDevice_DeviceIdAndStatus("dev-1", CommandStatus.PENDING))
            .thenReturn(Optional.empty());

        handler.process(Events.withVersion("DEVICE_COMMAND_COMPLETE", "dev-1", "2.0"));

        assertEquals(DeviceStatus.ACTIVE, device.getStatus());
    }
}
