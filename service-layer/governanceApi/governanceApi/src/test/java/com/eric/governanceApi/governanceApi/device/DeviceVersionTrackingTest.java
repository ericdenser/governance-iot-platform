package com.eric.governanceApi.governanceApi.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Map;

import org.junit.jupiter.api.Test;

import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.firmware.domain.Firmware;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareSensorConfig;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareStatus;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;
import com.eric.governanceApi.governanceApi.sensor.domain.Sensor;
import com.eric.governanceApi.governanceApi.support.Build;

// Which version a device runs, keeps for rollback and is trying to install
class DeviceVersionTrackingTest {

    private final Firmware fw = Build.firmware("app");
    private final FirmwareVersion v1 = Build.version(fw, "1.0", FirmwareStatus.DEPLOYED, 1);
    private final FirmwareVersion v2 = Build.version(fw, "2.0", FirmwareStatus.STAGED, 0);

    private Device runningV1() {
        Device d = Build.device("dev-1", DeviceStatus.ACTIVE);
        d.setFirmwareVersion(v1);
        return d;
    }

    @Test
    void startingAnUpdateRemembersTheTargetAndWaits() {
        Device d = runningV1();

        d.startUpdate(v2);

        assertEquals(DeviceStatus.COMMAND_PENDING, d.getStatus());
        assertEquals(v2, d.getAttemptedFirmwareVersion());
        assertEquals(v1, d.getFirmwareVersion());
    }

    @Test
    void finishingAnUpdateKeepsTheOldVersionForRollbackAndExpectsTheNewSensors() {
        Device d = runningV1();
        d.getSensorStatus().put("old", true);
        Sensor sensor = new Sensor();
        sensor.setCode("aht25");
        FirmwareSensorConfig cfg = new FirmwareSensorConfig();
        cfg.setSensor(sensor);
        v2.getSensorConfigs().add(cfg);
        d.startUpdate(v2);

        d.updatedTo(v2);

        assertEquals(DeviceStatus.ACTIVE, d.getStatus());
        assertEquals(v2, d.getFirmwareVersion());
        assertEquals(v1, d.getPreviousFirmwareVersion());
        assertNull(d.getAttemptedFirmwareVersion());
        assertEquals(Map.of("aht25", false), d.getSensorStatus());
    }

    @Test
    void anAbandonedUpdateLeavesTheVersionUntouched() {
        Device d = runningV1();
        d.startUpdate(v2);

        d.updateAbandoned();

        assertEquals(DeviceStatus.ACTIVE, d.getStatus());
        assertEquals(v1, d.getFirmwareVersion());
        assertNull(d.getAttemptedFirmwareVersion());
    }

    @Test
    void rollingBackForgetsTheVersionToRollBackTo() {
        Device d = runningV1();
        d.updatedTo(v2);

        d.rolledBackTo(v1);

        assertEquals(v1, d.getFirmwareVersion());
        assertNull(d.getPreviousFirmwareVersion());
    }
}
