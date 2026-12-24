package com.eric.governanceApi.governanceApi.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.HashMap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.data.core.PropertyReferenceException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.eric.governanceApi.governanceApi.command.service.CommandHistory;
import com.eric.governanceApi.governanceApi.event.service.DeviceEvents;
import com.eric.governanceApi.governanceApi.event.domain.EventRegistry;
import com.eric.governanceApi.governanceApi.error.domain.DeviceError;
import com.eric.governanceApi.governanceApi.error.domain.ErrorRecord;
import com.eric.governanceApi.governanceApi.error.service.DeviceErrors;
import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.group.domain.GroupRole;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareStatus;
import com.eric.governanceApi.governanceApi.shared.exception.ConflictException;
import com.eric.governanceApi.governanceApi.shared.exception.ResourceNotFoundException;
import com.eric.governanceApi.governanceApi.command.domain.CommandBatch;
import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroup;
import com.eric.governanceApi.governanceApi.firmware.domain.Firmware;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;
import com.eric.governanceApi.governanceApi.device.dto.DeviceSummaryDTO;
import com.eric.governanceApi.governanceApi.command.repository.CommandBatchRepository;
import com.eric.governanceApi.governanceApi.device.repository.DeviceRepository;
import com.eric.governanceApi.governanceApi.firmware.repository.FirmwareVersionRepository;
import com.eric.governanceApi.governanceApi.device.service.DeviceService;
import com.eric.governanceApi.governanceApi.live.service.HotStateService;
import com.eric.governanceApi.governanceApi.live.service.HotStateService.LiveState;
import com.eric.governanceApi.governanceApi.support.FlowTest;
import com.eric.governanceApi.governanceApi.support.TestAuth;
import com.eric.governanceApi.governanceApi.shared.web.GlobalExceptionHandler;
import com.eric.governanceApi.governanceApi.command.domain.CommandStatus;
import com.eric.governanceApi.governanceApi.command.dto.PendingCommandDTO;

// Which devices a user sees, and what deleting a device cleans up
@Import({ DeviceService.class, CommandHistory.class, DeviceEvents.class })
class DeviceAccessFlowTest extends FlowTest {

    @MockitoBean HotStateService hotState;

    @Autowired DeviceService deviceService;
    @Autowired DeviceRepository devices;
    @Autowired FirmwareVersionRepository versions;
    @Autowired CommandBatchRepository batches;
    @Autowired DeviceEvents deviceEvents;
    @Autowired DeviceErrors deviceErrors;

    @BeforeEach
    void noLiveData() {
        when(hotState.getLiveBulk(any())).thenReturn(Map.of());
        when(hotState.getLive(any())).thenReturn(LiveState.empty());
    }

    private List<String> namesSeen(String search, DeviceStatus status) {
        return deviceService.listAll(PageRequest.of(0, 50), search, status)
            .map(DeviceSummaryDTO::name).getContent().stream().sorted().toList();
    }

    @Test
    void aUserSeesOnlyTheDevicesOfTheirGroupsAndAnAdminSeesAll() {
        DeviceGroup team = group("team");
        Device mine = device("mine", DeviceStatus.ACTIVE, "ESP32_S3", null);
        Device hidden = device("hidden", DeviceStatus.ACTIVE, "ESP32_S3", null);
        join(mine, team);
        assign("viewer-1", team, GroupRole.VIEWER);
        sync();

        assertEquals(List.of("hidden", "mine"), namesSeen(null, null));

        TestAuth.user("viewer-1");
        assertEquals(List.of("mine"), namesSeen(null, null));
        assertEquals("mine", deviceService.getDevice(mine.getDeviceId()).name());
        assertThrows(ResourceNotFoundException.class, () -> deviceService.getDevice(hidden.getDeviceId()));
        assertThrows(ResourceNotFoundException.class,
            () -> deviceService.getCommands(hidden.getDeviceId(), PageRequest.of(0, 10)));
    }

    // The screens show a countdown with the same timeout the scheduler applies
    @Test
    void aDeviceExecutingACommandShowsWhichOneAndHowLongIsLeft() {
        Device busy = device("busy", DeviceStatus.COMMAND_PENDING, "ESP32_S3", null);
        device("idle", DeviceStatus.ACTIVE, "ESP32_S3", null);
        CommandBatch batch = new CommandBatch();
        batch.setCommandType(DeviceCommands.REBOOT);
        em.persist(batch);
        for (CommandStatus status : List.of(CommandStatus.TIMEOUT, CommandStatus.PENDING)) {
            CommandRecord record = new CommandRecord();
            record.setCommandType(DeviceCommands.REBOOT);
            record.setStatus(status);
            record.setSentAt(Instant.now().minusSeconds(100));
            record.setBatch(batch);
            busy.addCommandRecord(record);
            em.persist(record);
        }
        sync();

        Map<String, PendingCommandDTO> pending = new HashMap<>();
        deviceService.listAll(PageRequest.of(0, 50), null, null).forEach(d -> pending.put(d.name(), d.pendingCommand()));

        assertNull(pending.get("idle"));
        PendingCommandDTO shown = pending.get("busy");
        assertEquals("REBOOT", shown.command());
        assertEquals(300, shown.timeoutS());
        assertTrue(shown.remainingS() > 190 && shown.remainingS() <= 200, shown.toString());
    }

    @Test
    void theListFiltersByTextAndByStatus() {
        device("pump-north", DeviceStatus.ACTIVE, "ESP32_S3", null);
        device("pump-south", DeviceStatus.REVOKED, "ESP32_S3", null);
        device("gateway", DeviceStatus.ACTIVE, "LINUX_ARM64", null);
        sync();

        assertEquals(List.of("pump-north", "pump-south"), namesSeen("pump", null));
        assertEquals(List.of("gateway", "pump-north"), namesSeen(null, DeviceStatus.ACTIVE));
        assertEquals(List.of("pump-north"), namesSeen("PUMP", DeviceStatus.ACTIVE));
    }

    @Test
    void theListCarriesHardwareTypeAndModel() {
        Device pi = device("gateway", DeviceStatus.ACTIVE, "LINUX_ARM64", null);
        pi.setHardwareModel("Raspberry Pi 4 Model B Rev 1.4");
        sync();

        DeviceSummaryDTO row = deviceService.listAll(PageRequest.of(0, 10), null, null).getContent().get(0);

        assertEquals("LINUX_ARM64", row.chip());
        assertEquals("Raspberry Pi 4 Model B Rev 1.4", row.hardwareModel());
    }

    @Test
    void onlyAnAdminDeletesAndOnlyARevokedDevice() {
        Device active = device("active", DeviceStatus.ACTIVE, "ESP32_S3", null);
        sync();

        assertThrows(ConflictException.class, () -> deviceService.deleteDevice(active.getDeviceId()));

        TestAuth.user("member-1");
        assertThrows(SecurityException.class, () -> deviceService.deleteDevice(active.getDeviceId()));
    }

    @Test
    void deletingRemovesTheHistoryAndReleasesTheFirmwareVersion() {
        Firmware fw = firmware("app", "ESP32_S3", null);
        FirmwareVersion v1 = version(fw, "1.0", FirmwareStatus.DEPLOYED);
        v1.setDeployCount(1);
        DeviceGroup team = group("team");
        Device device = device("old", DeviceStatus.REVOKED, "ESP32_S3", v1);
        join(device, team);
        CommandBatch batch = new CommandBatch();
        batch.setCommandType(DeviceCommands.REBOOT);
        em.persist(batch);
        CommandRecord record = new CommandRecord();
        record.setCommandType(DeviceCommands.REBOOT);
        record.setBatch(batch);
        device.addCommandRecord(record);
        sync();

        deviceService.deleteDevice(device.getDeviceId());
        sync();

        assertTrue(devices.findByDeviceId(device.getDeviceId()).isEmpty());
        assertTrue(batches.findByBatchId(batch.getBatchId()).isEmpty());
        FirmwareVersion released = versions.findByFirmwareVersionId(v1.getFirmwareVersionId()).orElseThrow();
        assertEquals(0, released.getDeployCount());
        assertEquals(FirmwareStatus.STAGED, released.getStatus());
    }

    @Test
    void eventAndErrorSearchShowAUserOnlyTheirGroupsDevices() {
        DeviceGroup team = group("team");
        Device mine = device("mine", DeviceStatus.ACTIVE, "ESP32_S3", null);
        Device hidden = device("hidden", DeviceStatus.ACTIVE, "ESP32_S3", null);
        join(mine, team);
        assign("viewer-1", team, GroupRole.VIEWER);
        for (Device d : List.of(mine, hidden)) {
            EventRegistry event = new EventRegistry();
            event.setEventName("DEVICE_HEALTH");
            event.setDevice(d);
            event.setOcurredAt(Instant.now());
            em.persist(event);
            ErrorRecord error = new ErrorRecord();
            error.setError(DeviceError.NVS_WRITE_FAIL);
            error.setDevice(d);
            em.persist(error);
        }
        sync();
        PageRequest page = PageRequest.of(0, 10);

        assertEquals(2, deviceEvents.search(null, "DEVICE_HEALTH", null, null, page).getTotalElements());
        assertEquals(0, deviceEvents.search(null, "OTHER", null, null, page).getTotalElements());
        assertEquals(2, deviceErrors.search(null, null, null, null, null, page).getTotalElements());

        TestAuth.user("viewer-1");
        assertEquals(1, deviceEvents.search(null, null, null, null, page).getTotalElements());
        assertEquals(1, deviceErrors.search(null, null, null, null, null, page).getTotalElements());
        assertEquals(1, deviceService.getEvents(mine.getDeviceId(), page).getTotalElements());
        assertEquals(1, deviceService.getErrors(mine.getDeviceId(), page).getTotalElements());
    }

    @Test
    void injectedSortIsRejectedBeforeAnySqlAndAnswers400() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        MockHttpServletRequest request = new MockHttpServletRequest();
        for (String field : List.of("createdAt", "keycloakInternalIdx")) {
            PropertyReferenceException ex = assertThrows(PropertyReferenceException.class,
                () -> deviceEvents.search(null, null, null, null, PageRequest.of(0, 10, Sort.by(field))));
            assertEquals(HttpStatus.BAD_REQUEST, handler.handlePropertyReference(ex, request).getStatusCode());
        }
        for (String field : List.of("desc ORDER BY 1-- BwOw", "ocurredAt; DROP TABLE devices", "(select 1)")) {
            InvalidDataAccessApiUsageException ex = assertThrows(InvalidDataAccessApiUsageException.class,
                () -> deviceEvents.search(null, null, null, null, PageRequest.of(0, 10, Sort.by(field))));
            assertEquals(HttpStatus.BAD_REQUEST,
                handler.handleInvalidDataAccess(ex, request, new MockHttpServletResponse()).getStatusCode());
        }
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, handler.handleInvalidDataAccess(
            new InvalidDataAccessApiUsageException("other misuse"), request, new MockHttpServletResponse()).getStatusCode());
        assertEquals(0, deviceEvents.search(null, null, null, null, PageRequest.of(0, 10, Sort.by("ocurredAt"))).getTotalElements());
    }
}
