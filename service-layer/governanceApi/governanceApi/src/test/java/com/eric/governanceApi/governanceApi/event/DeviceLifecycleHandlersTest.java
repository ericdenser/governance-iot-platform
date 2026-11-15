package com.eric.governanceApi.governanceApi.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.eric.governanceApi.governanceApi.enums.DeviceCommands;
import com.eric.governanceApi.governanceApi.enums.status.CommandStatus;
import com.eric.governanceApi.governanceApi.enums.status.DeviceHealth;
import com.eric.governanceApi.governanceApi.enums.status.DeviceStatus;
import com.eric.governanceApi.governanceApi.enums.status.FirmwareStatus;
import com.eric.governanceApi.governanceApi.model.entity.CommandRecord;
import com.eric.governanceApi.governanceApi.model.entity.Device;
import com.eric.governanceApi.governanceApi.model.entity.EventRegistry;
import com.eric.governanceApi.governanceApi.model.entity.FirmwareVersion;
import com.eric.governanceApi.governanceApi.repository.CommandRecordRepository;
import com.eric.governanceApi.governanceApi.repository.DeviceRepository;
import com.eric.governanceApi.governanceApi.repository.EventRegistryRepository;
import com.eric.governanceApi.governanceApi.service.EventHandlers.DeviceBatteryRecoverHandler;
import com.eric.governanceApi.governanceApi.service.EventHandlers.DeviceCriticalBatteryHandler;
import com.eric.governanceApi.governanceApi.service.EventHandlers.DeviceHealthRecoveredHandler;
import com.eric.governanceApi.governanceApi.service.EventHandlers.DeviceHealthWarningHandler;
import com.eric.governanceApi.governanceApi.service.EventHandlers.DeviceOtaFailedHandler;
import com.eric.governanceApi.governanceApi.service.EventHandlers.DeviceProvisionedHandler;
import com.eric.governanceApi.governanceApi.support.Build;
import com.eric.governanceApi.governanceApi.support.Events;

// Provisioned, battery, health and update-failed events: each one is a small status rule
class DeviceLifecycleHandlersTest {

    private final DeviceRepository devices = mock(DeviceRepository.class);
    private final EventRegistryRepository events = mock(EventRegistryRepository.class);
    private final CommandRecordRepository commands = mock(CommandRecordRepository.class);

    private Device stored(DeviceStatus status) {
        Device device = Build.device("dev-1", status);
        when(devices.findByDeviceId("dev-1")).thenReturn(Optional.of(device));
        return device;
    }

    private EventRegistry savedEvent() {
        ArgumentCaptor<EventRegistry> saved = ArgumentCaptor.forClass(EventRegistry.class);
        verify(events).save(saved.capture());
        return saved.getValue();
    }

    @Test
    void provisionedActivatesADeviceThatWasRegistering() {
        Device device = stored(DeviceStatus.PROVISIONING);
        FirmwareVersion provisioning = Build.version(Build.firmware("prov"), "1.0", FirmwareStatus.STAGED, 0);
        device.setFirmwareVersion(provisioning);

        new DeviceProvisionedHandler(devices, events).process(Events.of("DEVICE_PROVISIONED", "dev-1"));

        assertEquals(DeviceStatus.ACTIVE, device.getStatus());
        assertEquals(1, provisioning.getDeployCount());
        assertEquals(FirmwareStatus.DEPLOYED, provisioning.getStatus());
        assertTrue(savedEvent().isCompleted());
    }

    @Test
    void provisionedIsIgnoredForADeviceInAnyOtherStatus() {
        Device device = stored(DeviceStatus.REVOKED);

        new DeviceProvisionedHandler(devices, events).process(Events.of("DEVICE_PROVISIONED", "dev-1"));

        assertEquals(DeviceStatus.REVOKED, device.getStatus());
        assertFalse(savedEvent().isCompleted());
    }

    @Test
    void provisionedWorksForADeviceWithoutFirmwareVersion() {
        Device device = stored(DeviceStatus.PROVISIONING);

        new DeviceProvisionedHandler(devices, events).process(Events.of("DEVICE_PROVISIONED", "dev-1"));

        assertEquals(DeviceStatus.ACTIVE, device.getStatus());
    }

    @Test
    void criticalBatteryAndRecoveryMoveTheStatusBackAndForth() {
        Device device = stored(DeviceStatus.ACTIVE);

        new DeviceCriticalBatteryHandler(devices, events).process(Events.of("DEVICE_CRITICAL_BATTERY", "dev-1"));
        assertEquals(DeviceStatus.CRITICAL_BATTERY, device.getStatus());

        new DeviceBatteryRecoverHandler(devices, events).process(Events.of("DEVICE_BATTERY_RECOVERED", "dev-1"));
        assertEquals(DeviceStatus.ACTIVE, device.getStatus());
        assertEquals(Events.AT, device.getLastSeen());
    }

    @Test
    void healthWarningStoresTheReasonsAndDescribesTheReadings() {
        Device device = stored(DeviceStatus.ACTIVE);

        new DeviceHealthWarningHandler(devices, events).process(Events.withDetails("DEVICE_HEALTH_WARNING", "dev-1",
            Map.of("reasons", "LOW_BATTERY,HIGH_TEMP", "batteryMv", 3300, "tempC", 71.5)));

        assertEquals(DeviceHealth.WARNING, device.getHealth());
        assertEquals("LOW_BATTERY,HIGH_TEMP", device.getHealthReason());
        assertEquals("Alerta: bateria baixa (3300 mV), temperatura alta (71.5 °C).", savedEvent().getResultMessage());
    }

    @Test
    void healthRecoveredClearsTheWarning() {
        Device device = stored(DeviceStatus.ACTIVE);
        device.setHealth(DeviceHealth.WARNING);
        device.setHealthReason("LOW_BATTERY");

        new DeviceHealthRecoveredHandler(devices, events).process(Events.withDetails("DEVICE_HEALTH_RECOVERED", "dev-1", null));

        assertEquals(DeviceHealth.OK, device.getHealth());
        assertNull(device.getHealthReason());
    }

    @Test
    void healthDoesNotTouchTheDeviceStatus() {
        Device device = stored(DeviceStatus.COMMAND_PENDING);

        new DeviceHealthWarningHandler(devices, events).process(Events.withDetails("DEVICE_HEALTH_WARNING", "dev-1",
            Map.of("reasons", "HIGH_TEMP")));

        assertEquals(DeviceStatus.COMMAND_PENDING, device.getStatus());
    }

    @Test
    void updateFailedFailsThePendingCommandAndFreesTheDevice() {
        Device device = stored(DeviceStatus.COMMAND_PENDING);
        device.setAttemptedFirmwareVersion(Build.version(Build.firmware("app"), "2.0", FirmwareStatus.STAGED, 0));
        CommandRecord record = Build.pending(device, DeviceCommands.UPDATE, "ver-app-2.0");
        when(commands.findFirstByTargetDevice_DeviceIdAndStatus("dev-1", CommandStatus.PENDING))
            .thenReturn(Optional.of(record));

        new DeviceOtaFailedHandler(devices, events, commands).process(
            Events.withParams("DEVICE_UPDATE_FAILED", "dev-1", "1.0", Map.of("invalid_ver", 2, "reason", "sha_mismatch")));

        assertEquals(DeviceStatus.ACTIVE, device.getStatus());
        assertNull(device.getAttemptedFirmwareVersion());
        assertEquals(CommandStatus.FAILED, record.getStatus());
        assertEquals("OTA falhou (reason: sha_mismatch).", record.getErrorMessage());
    }
}
