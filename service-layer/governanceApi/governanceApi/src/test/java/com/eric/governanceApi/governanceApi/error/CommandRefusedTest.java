package com.eric.governanceApi.governanceApi.error;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.command.domain.CommandStatus;
import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.command.repository.CommandRecordRepository;
import com.eric.governanceApi.governanceApi.command.service.PendingCommands;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.device.repository.DeviceRepository;
import com.eric.governanceApi.governanceApi.device.service.Devices;
import com.eric.governanceApi.governanceApi.error.domain.DeviceError;
import com.eric.governanceApi.governanceApi.error.domain.ErrorRecord;
import com.eric.governanceApi.governanceApi.error.domain.ErrorStatus;
import com.eric.governanceApi.governanceApi.error.dto.DeviceErrorDTO;
import com.eric.governanceApi.governanceApi.error.handler.ErrorCommandRefusedHandler;
import com.eric.governanceApi.governanceApi.error.repository.ErrorRecordRepository;
import com.eric.governanceApi.governanceApi.error.service.ErrorDispatcherService;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareStatus;
import com.eric.governanceApi.governanceApi.support.Build;

// A command the firmware refuses fails at once instead of waiting for the timeout
class CommandRefusedTest {

    private static final Instant AT = Instant.parse("2026-01-10T12:00:00Z");

    private final DeviceRepository devices = mock(DeviceRepository.class);
    private final ErrorRecordRepository errors = mock(ErrorRecordRepository.class);
    private final CommandRecordRepository commands = mock(CommandRecordRepository.class);
    private final ErrorDispatcherService dispatcher = new ErrorDispatcherService(
        List.of(new ErrorCommandRefusedHandler(new Devices(devices), errors, new PendingCommands(commands))),
        new Devices(devices), errors);

    private static DeviceErrorDTO refused(String details) {
        return new DeviceErrorDTO("dev-1", "AA:BB", "1.0", "lab",
            String.valueOf(DeviceError.COMMAND_RESPONSE_INVALID.ordinal()), "Comando recusado",
            "CommandProcessor::manage", details, false, AT);
    }

    private Device waiting() {
        Device device = Build.device("dev-1", DeviceStatus.COMMAND_PENDING);
        when(devices.findByDeviceId("dev-1")).thenReturn(Optional.of(device));
        return device;
    }

    private CommandRecord pending(Device device, DeviceCommands type) {
        CommandRecord record = Build.pending(device, type, null);
        when(commands.findFirstByTargetDevice_DeviceIdAndStatus("dev-1", CommandStatus.PENDING))
            .thenReturn(Optional.of(record));
        return record;
    }

    @Test
    void refusedCommandFailsAtOnceAndFreesTheDevice() {
        Device device = waiting();
        CommandRecord record = pending(device, DeviceCommands.WIFI_SWITCH);

        dispatcher.dispatch(refused("{\"command\": \"WIFI_SWITCH\"}"));

        assertEquals(CommandStatus.FAILED, record.getStatus());
        assertEquals("Comando recusado", record.getErrorMessage());
        assertEquals(DeviceStatus.ACTIVE, device.getStatus());
        ArgumentCaptor<ErrorRecord> saved = ArgumentCaptor.forClass(ErrorRecord.class);
        verify(errors).save(saved.capture());
        assertEquals(DeviceError.COMMAND_RESPONSE_INVALID, saved.getValue().getError());
        assertEquals(ErrorStatus.NOT_FIXABLE, saved.getValue().getStatus());
    }

    @Test
    void refusalOfAnotherCommandLeavesThePendingOneAlone() {
        Device device = waiting();
        CommandRecord record = pending(device, DeviceCommands.REBOOT);

        dispatcher.dispatch(refused("{\"command\": \"WIFI_SWITCH\"}"));

        assertEquals(CommandStatus.PENDING, record.getStatus());
        assertEquals(DeviceStatus.COMMAND_PENDING, device.getStatus());
        verify(errors).save(any(ErrorRecord.class));
    }

    @Test
    void refusedUpdateForgetsTheTargetVersion() {
        Device device = waiting();
        device.setAttemptedFirmwareVersion(Build.version(Build.firmware("app"), "2.0", FirmwareStatus.STAGED, 0));
        CommandRecord record = pending(device, DeviceCommands.UPDATE);

        dispatcher.dispatch(refused(null));

        assertEquals(CommandStatus.FAILED, record.getStatus());
        assertNull(device.getAttemptedFirmwareVersion());
        assertEquals(DeviceStatus.ACTIVE, device.getStatus());
    }

    @Test
    void refusalWithoutPendingCommandOnlyRecordsTheError() {
        Device device = Build.device("dev-1", DeviceStatus.REVOKED);
        when(devices.findByDeviceId("dev-1")).thenReturn(Optional.of(device));
        when(commands.findFirstByTargetDevice_DeviceIdAndStatus("dev-1", CommandStatus.PENDING)).thenReturn(Optional.empty());

        dispatcher.dispatch(refused("not json"));

        assertEquals(DeviceStatus.REVOKED, device.getStatus());
        verify(errors).save(any(ErrorRecord.class));
        verify(commands, never()).save(any());
    }
}
