package com.eric.governanceApi.governanceApi.firmware;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareStatus;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;
import com.eric.governanceApi.governanceApi.support.Build;

// How a version's status follows the devices that run it
class FirmwareVersionUsageTest {

    private FirmwareVersion version(FirmwareStatus status, int deployCount) {
        return Build.version(Build.firmware("app"), "1.0", status, deployCount);
    }

    @Test
    void theFirstDeviceMakesItDeployed() {
        FirmwareVersion v = version(FirmwareStatus.STAGED, 0);

        v.installed();

        assertEquals(1, v.getDeployCount());
        assertEquals(FirmwareStatus.DEPLOYED, v.getStatus());
    }

    @Test
    void theLastDeviceLeavingMakesItStagedAgain() {
        FirmwareVersion v = version(FirmwareStatus.DEPLOYED, 2);

        v.released();
        assertEquals(FirmwareStatus.DEPLOYED, v.getStatus());

        v.released();
        assertEquals(0, v.getDeployCount());
        assertEquals(FirmwareStatus.STAGED, v.getStatus());
    }

    @Test
    void theCountNeverGoesBelowZero() {
        FirmwareVersion v = version(FirmwareStatus.STAGED, 0);

        v.released();

        assertEquals(0, v.getDeployCount());
    }

    @Test
    void aDeprecatedVersionStaysDeprecatedWhateverDevicesDo() {
        FirmwareVersion v = version(FirmwareStatus.DEPRECATED, 1);

        v.installed();
        assertEquals(FirmwareStatus.DEPRECATED, v.getStatus());

        v.released();
        v.released();
        assertEquals(FirmwareStatus.DEPRECATED, v.getStatus());
    }

    @Test
    void retiringDeprecatesAndKeepsTheCount() {
        FirmwareVersion v = version(FirmwareStatus.DEPLOYED, 3);

        v.retire();

        assertEquals(FirmwareStatus.DEPRECATED, v.getStatus());
        assertEquals(3, v.getDeployCount());
    }
}
