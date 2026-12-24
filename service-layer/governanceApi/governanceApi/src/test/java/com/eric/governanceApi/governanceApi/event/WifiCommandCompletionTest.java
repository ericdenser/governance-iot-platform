package com.eric.governanceApi.governanceApi.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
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
import com.eric.governanceApi.governanceApi.error.handler.ErrorPlatformSetFailedHandler;
import com.eric.governanceApi.governanceApi.error.handler.ErrorWifiSwitchFailedHandler;
import com.eric.governanceApi.governanceApi.error.repository.ErrorRecordRepository;
import com.eric.governanceApi.governanceApi.error.service.ErrorDispatcherService;
import com.eric.governanceApi.governanceApi.event.handler.DeviceCommandHandler;
import com.eric.governanceApi.governanceApi.event.repository.EventRegistryRepository;
import com.eric.governanceApi.governanceApi.firmware.repository.FirmwareVersionRepository;
import com.eric.governanceApi.governanceApi.firmware.service.FirmwareVersions;
import com.eric.governanceApi.governanceApi.support.Build;
import com.eric.governanceApi.governanceApi.support.Events;

// The platform keeps which network is the primary and which the backup (names only)
class WifiCommandCompletionTest {

    private static final Instant AT = Instant.parse("2026-01-10T12:00:00Z");
    private static final String SWITCH_FAILED = String.valueOf(DeviceError.WIFI_SWITCH_FAILED.ordinal());

    private final DeviceRepository devices = mock(DeviceRepository.class);
    private final CommandRecordRepository commands = mock(CommandRecordRepository.class);
    private final ErrorRecordRepository errors = mock(ErrorRecordRepository.class);
    private final DeviceCommandHandler completed = new DeviceCommandHandler(new Devices(devices),
        mock(EventRegistryRepository.class), new FirmwareVersions(mock(FirmwareVersionRepository.class)),
        new PendingCommands(commands));
    private final ErrorDispatcherService errorDispatcher = new ErrorDispatcherService(
        List.of(new ErrorWifiSwitchFailedHandler(new Devices(devices), errors, new PendingCommands(commands)),
            new ErrorPlatformSetFailedHandler(new Devices(devices), errors, new PendingCommands(commands))),
        new Devices(devices), errors);

    private Device waiting(String wifi, String backup) {
        Device device = Build.device("dev-1", DeviceStatus.COMMAND_PENDING);
        device.setWifiSsid(wifi);
        device.setBackupSsid(backup);
        when(devices.findByDeviceId("dev-1")).thenReturn(Optional.of(device));
        return device;
    }

    private CommandRecord pending(Device device, DeviceCommands type, String payload) {
        CommandRecord record = Build.pending(device, type, null);
        record.setPayload(payload);
        when(commands.findFirstByTargetDevice_DeviceIdAndStatus("dev-1", CommandStatus.PENDING))
            .thenReturn(Optional.of(record));
        return record;
    }

    private static DeviceErrorDTO switchFailed(String reason, boolean resolved) {
        return new DeviceErrorDTO("dev-1", "AA:BB", "1.0", "lab", SWITCH_FAILED, "Troca para a rede spare falhou",
            "CORE::handle_wifi_connecting", "{\"ssid\": \"spare\", \"reason\": \"" + reason + "\"}", resolved, AT);
    }

    @Test
    void setCompleteStoresBackupSsid() {
        Device device = waiting("lab", null);
        CommandRecord record = pending(device, DeviceCommands.WIFI_SET, "{\"ssid\":\"novo\",\"password\":\"***\"}");

        completed.process(Events.of("DEVICE_COMMAND_COMPLETE", "dev-1"));

        assertEquals("novo", device.getBackupSsid());
        assertEquals("lab", device.getWifiSsid());
        assertEquals(CommandStatus.COMPLETED_SUCCESS, record.getStatus());
        assertEquals(DeviceStatus.ACTIVE, device.getStatus());
    }

    @Test
    void setCompleteKeepsQuotesInTheSsid() {
        Device device = waiting("lab", null);
        pending(device, DeviceCommands.WIFI_SET, "{\"ssid\":\"Casa \\\"2\\\" ção\",\"password\":\"***\"}");

        completed.process(Events.of("DEVICE_COMMAND_COMPLETE", "dev-1"));

        assertEquals("Casa \"2\" ção", device.getBackupSsid());
    }

    @Test
    void switchCompleteSwapsSsids() {
        Device device = waiting("lab", "spare");
        CommandRecord record = pending(device, DeviceCommands.WIFI_SWITCH, null);

        completed.process(Events.of("DEVICE_COMMAND_COMPLETE", "dev-1"));

        assertEquals("spare", device.getWifiSsid());
        assertEquals("lab", device.getBackupSsid());
        assertEquals(CommandStatus.COMPLETED_SUCCESS, record.getStatus());
    }

    @Test
    void switchFailedFailsTheCommand() {
        Device device = waiting("lab", "spare");
        CommandRecord record = pending(device, DeviceCommands.WIFI_SWITCH, null);

        errorDispatcher.dispatch(switchFailed("broker", false));

        assertEquals(CommandStatus.FAILED, record.getStatus());
        assertEquals("Troca para a rede spare falhou (broker)", record.getErrorMessage());
        assertEquals(DeviceStatus.ACTIVE, device.getStatus());
        assertEquals("lab", device.getWifiSsid());
        assertEquals("spare", device.getBackupSsid());
        ArgumentCaptor<ErrorRecord> saved = ArgumentCaptor.forClass(ErrorRecord.class);
        verify(errors).save(saved.capture());
        assertEquals(DeviceError.WIFI_SWITCH_FAILED, saved.getValue().getError());
    }

    @Test
    void switchFailedWithoutPendingCommand() {
        Device device = Build.device("dev-1", DeviceStatus.ACTIVE);
        when(devices.findByDeviceId("dev-1")).thenReturn(Optional.of(device));
        when(commands.findFirstByTargetDevice_DeviceIdAndStatus("dev-1", CommandStatus.PENDING)).thenReturn(Optional.empty());

        errorDispatcher.dispatch(switchFailed("wifi", false));

        verify(errors).save(any(ErrorRecord.class));
        assertEquals(DeviceStatus.ACTIVE, device.getStatus());
    }

    @Test
    void resolvedSwitchFailureClosesTheRecord() {
        waiting("lab", "spare");
        ErrorRecord open = new ErrorRecord();
        open.setError(DeviceError.WIFI_SWITCH_FAILED);
        open.setStatus(ErrorStatus.PENDING);
        when(errors.findLatestByDeviceAndErrorAndStatus("dev-1", DeviceError.WIFI_SWITCH_FAILED, ErrorStatus.PENDING))
            .thenReturn(Optional.of(open));

        errorDispatcher.dispatch(switchFailed("wifi", true));

        assertEquals(ErrorStatus.FIXED, open.getStatus());
        assertNull(open.getMessage());
    }

    @Test
    void platformSetFailedFailsTheCommandWithTheReason() {
        Device device = waiting("lab", null);
        CommandRecord record = pending(device, DeviceCommands.PLATFORM_SET, null);

        errorDispatcher.dispatch(new DeviceErrorDTO("dev-1", "AA:BB", "1.0", "lab",
            String.valueOf(DeviceError.PLATFORM_SET_FAILED.ordinal()), "Troca para a plataforma mqtt://new:1883 falhou",
            "CORE::load_platform", "{\"mqtt_uri\": \"mqtt://new:1883\", \"reason\": \"token\"}", false, AT));

        assertEquals(CommandStatus.FAILED, record.getStatus());
        assertEquals("Troca para a plataforma mqtt://new:1883 falhou (token)", record.getErrorMessage());
        assertEquals(DeviceStatus.ACTIVE, device.getStatus());
    }
}
