package com.eric.governanceApi.governanceApi.error;

import com.eric.governanceApi.governanceApi.device.service.Devices;
import com.eric.governanceApi.governanceApi.command.service.PendingCommands;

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

import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.error.domain.DeviceError;
import com.eric.governanceApi.governanceApi.command.domain.CommandStatus;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.error.domain.ErrorStatus;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareStatus;
import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.error.domain.ErrorRecord;
import com.eric.governanceApi.governanceApi.error.dto.DeviceErrorDTO;
import com.eric.governanceApi.governanceApi.command.repository.CommandRecordRepository;
import com.eric.governanceApi.governanceApi.device.repository.DeviceRepository;
import com.eric.governanceApi.governanceApi.error.repository.ErrorRecordRepository;
import com.eric.governanceApi.governanceApi.error.service.ErrorDispatcherService;
import com.eric.governanceApi.governanceApi.error.handler.ErrorOtaFailedHandler;
import com.eric.governanceApi.governanceApi.error.handler.ErrorRollbackFailedHandler;
import com.eric.governanceApi.governanceApi.support.Build;

class DeviceErrorHandlingTest {

    private static final Instant AT = Instant.parse("2026-01-10T12:00:00Z");
    private static final String OTA_FAIL = String.valueOf(DeviceError.OTA_FAIL.ordinal());
    private static final String ROLLBACK_FAILED = String.valueOf(DeviceError.FIRMWARE_ROLLBACK_FAILED.ordinal());
    private static final String WIFI_TIMEOUT = String.valueOf(DeviceError.WIFI_TIMEOUT.ordinal());
    private static final String HTTP_REQUEST_FAIL = String.valueOf(DeviceError.HTTP_REQUEST_FAIL.ordinal());

    private final DeviceRepository devices = mock(DeviceRepository.class);
    private final ErrorRecordRepository errors = mock(ErrorRecordRepository.class);
    private final CommandRecordRepository commands = mock(CommandRecordRepository.class);
    private final ErrorOtaFailedHandler otaFailed = new ErrorOtaFailedHandler(new Devices(devices), errors, new PendingCommands(commands));
    private final ErrorRollbackFailedHandler rollbackFailed = new ErrorRollbackFailedHandler(new Devices(devices), errors, new PendingCommands(commands));
    private final ErrorDispatcherService dispatcher =
        new ErrorDispatcherService(List.of(otaFailed, rollbackFailed), new Devices(devices), errors);

    private static DeviceErrorDTO error(String code, boolean resolved) {
        return new DeviceErrorDTO("dev-1", "AA:BB", "1.0", "wifi", code, "message from device", "OtaManager",
                                  "{\"extra\":1}", resolved, AT);
    }

    private Device stored(DeviceStatus status) {
        Device device = Build.device("dev-1", status);
        when(devices.findByDeviceId("dev-1")).thenReturn(Optional.of(device));
        return device;
    }

    private CommandRecord pendingUpdate(Device device) {
        CommandRecord record = Build.pending(device, DeviceCommands.UPDATE, "ver-app-2.0");
        when(commands.findFirstByTargetDevice_DeviceIdAndStatus("dev-1", CommandStatus.PENDING))
            .thenReturn(Optional.of(record));
        return record;
    }

    private ErrorRecord savedError() {
        ArgumentCaptor<ErrorRecord> saved = ArgumentCaptor.forClass(ErrorRecord.class);
        verify(errors).save(saved.capture());
        return saved.getValue();
    }

    @Test
    void errorCodeIsTheEnumPositionAndAnythingElseIsUnknown() {
        assertEquals(DeviceError.OTA_FAIL, DeviceError.fromCode(OTA_FAIL));
        assertEquals(DeviceError.UNKNOWN, DeviceError.fromCode("9999"));
        assertEquals(DeviceError.UNKNOWN, DeviceError.fromCode("-1"));
        assertEquals(DeviceError.UNKNOWN, DeviceError.fromCode("OTA_FAIL"));
    }

    @Test
    void otaFailureFailsThePendingCommandAndFreesTheDevice() {
        Device device = stored(DeviceStatus.COMMAND_PENDING);
        device.setAttemptedFirmwareVersion(Build.version(Build.firmware("app"), "2.0", FirmwareStatus.STAGED, 0));
        CommandRecord record = pendingUpdate(device);

        dispatcher.dispatch(error(OTA_FAIL, false));

        assertEquals(DeviceStatus.ACTIVE, device.getStatus());
        assertNull(device.getAttemptedFirmwareVersion());
        assertEquals(CommandStatus.FAILED, record.getStatus());
        assertEquals("message from device", record.getErrorMessage());
        ErrorRecord saved = savedError();
        assertEquals(DeviceError.OTA_FAIL, saved.getError());
        assertEquals(ErrorStatus.PENDING, saved.getStatus());
        assertEquals(device, saved.getDevice());
    }

    @Test
    void otaFailureWithoutPendingCommandStillFreesTheDevice() {
        Device device = stored(DeviceStatus.COMMAND_PENDING);
        when(commands.findFirstByTargetDevice_DeviceIdAndStatus(any(), any())).thenReturn(Optional.empty());

        dispatcher.dispatch(error(OTA_FAIL, false));

        assertEquals(DeviceStatus.ACTIVE, device.getStatus());
        assertEquals(DeviceError.OTA_FAIL, savedError().getError());
    }

    @Test
    void resolvedOtaFailureClosesTheOpenErrorInsteadOfCreatingAnother() {
        ErrorRecord open = new ErrorRecord();
        when(errors.findLatestByDeviceAndErrorAndStatus("dev-1", DeviceError.OTA_FAIL, ErrorStatus.PENDING))
            .thenReturn(Optional.of(open));

        dispatcher.dispatch(error(OTA_FAIL, true));

        assertEquals(ErrorStatus.FIXED, open.getStatus());
        assertEquals(AT, open.getFixedAt());
        verify(devices, never()).findByDeviceId(any());
    }

    @Test
    void rollbackFailureIsRecordedAsNotFixableAndFailsTheCommand() {
        Device device = stored(DeviceStatus.COMMAND_PENDING);
        CommandRecord record = pendingUpdate(device);

        dispatcher.dispatch(error(ROLLBACK_FAILED, false));

        assertEquals(ErrorStatus.NOT_FIXABLE, savedError().getStatus());
        assertEquals(CommandStatus.FAILED, record.getStatus());
        assertEquals(DeviceStatus.ACTIVE, device.getStatus());
    }

    @Test
    void anErrorWithoutSpecificHandlerIsOnlyRecorded() {
        Device device = stored(DeviceStatus.COMMAND_PENDING);

        dispatcher.dispatch(error(WIFI_TIMEOUT, false));

        ErrorRecord saved = savedError();
        assertEquals(DeviceError.WIFI_TIMEOUT, saved.getError());
        assertEquals(ErrorStatus.PENDING, saved.getStatus());
        assertEquals(DeviceStatus.COMMAND_PENDING, device.getStatus());
        assertEquals(AT, device.getLastSeen());
    }

    @Test
    void aResolvedErrorWithoutSpecificHandlerClosesEveryOpenOneInsteadOfCreatingAnother() {
        Device device = stored(DeviceStatus.ACTIVE);
        ErrorRecord first = new ErrorRecord();
        ErrorRecord second = new ErrorRecord();
        when(errors.findByDevice_DeviceIdAndErrorAndStatus("dev-1", DeviceError.HTTP_REQUEST_FAIL, ErrorStatus.PENDING))
            .thenReturn(List.of(first, second));

        dispatcher.dispatch(error(HTTP_REQUEST_FAIL, true));

        for (ErrorRecord record : List.of(first, second)) {
            assertEquals(ErrorStatus.FIXED, record.getStatus());
            assertEquals(AT, record.getFixedAt());
        }
        verify(errors).saveAll(List.of(first, second));
        verify(errors, never()).save(any());
        assertEquals(AT, device.getLastSeen());
    }

    @Test
    void aResolvedErrorWithNothingOpenIsRecordedAsFixed() {
        stored(DeviceStatus.ACTIVE);

        dispatcher.dispatch(error(WIFI_TIMEOUT, true));

        assertEquals(ErrorStatus.FIXED, savedError().getStatus());
    }

    @Test
    void errorsFromUnknownDevicesOrWithoutCodeAreDropped() {
        when(devices.findByDeviceId("dev-1")).thenReturn(Optional.empty());

        dispatcher.dispatch(error(WIFI_TIMEOUT, false));
        dispatcher.dispatch(error(null, false));

        verify(errors, never()).save(any());
    }
}
