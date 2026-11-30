package com.eric.governanceApi.governanceApi.hardware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockMultipartFile;

import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.firmware.dto.CreateFirmwareRequestDTO;
import com.eric.governanceApi.governanceApi.firmware.service.FirmwareService;
import com.eric.governanceApi.governanceApi.hardware.domain.HardwareFamily;
import com.eric.governanceApi.governanceApi.hardware.domain.HardwareProfile;
import com.eric.governanceApi.governanceApi.hardware.service.HardwareProfiles;
import com.eric.governanceApi.governanceApi.support.FlowTest;
import com.eric.governanceApi.governanceApi.support.TestAuth;

// Hardware types are rows: the migration seeds the three the code knew, and only known, active ones take new records
class HardwareProfilesFlowTest extends FlowTest {

    @Autowired HardwareProfiles hardwareProfiles;
    @Autowired FirmwareService firmwareService;

    @BeforeEach
    void asAdmin() {
        TestAuth.admin("admin-1");
    }

    private static MockMultipartFile espImage() {
        byte[] bytes = new byte[40_000];
        bytes[0] = (byte) 0xE9;
        bytes[12] = 9;   // chip id: ESP32-S3
        return new MockMultipartFile("file", "app.bin", "application/octet-stream", bytes);
    }

    private static CreateFirmwareRequestDTO request(String chip) {
        return new CreateFirmwareRequestDTO("app", "description", "1.0", false, null, false, null, null, chip);
    }

    @Test
    void theMigrationSeedsTheHardwareTheCodeUsedToKnow() {
        assertEquals(List.of("ESP32-S3", "ESP8266", "Linux ARM64"),
            hardwareProfiles.all().stream().map(HardwareProfile::getLabel).toList());

        HardwareProfile s3 = hardwareProfiles.require("ESP32_S3");
        assertEquals(HardwareFamily.ESP_IDF, s3.getFamily());
        assertEquals(9, s3.getImageChipId());
        assertEquals(0x9000, s3.getNvsOffset());
        assertTrue(s3.supports("DEEP_SLEEP"));
        assertFalse(hardwareProfiles.require("LINUX_ARM64").supports("DEEP_SLEEP"));
        assertEquals(183, hardwareProfiles.require("LINUX_ARM64").getElfMachine());
    }

    @Test
    void anOldRequestWithoutHardwareIsAnEsp32S3() throws Exception {
        assertEquals("ESP32_S3", firmwareService.createFirmware(espImage(), request(null)).targetChip());
    }

    @Test
    void anUnknownHardwareIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> firmwareService.createFirmware(espImage(), request("ESP32_C6")));
    }

    @Test
    void anInactiveHardwareTakesNoNewRecordsButKeepsTheOldOnes() throws Exception {
        firmwareService.createFirmware(espImage(), request("ESP32_S3"));
        HardwareProfile s3 = hardwareProfiles.require("ESP32_S3");
        s3.setActive(false);
        sync();

        assertThrows(IllegalArgumentException.class, () -> firmwareService.createFirmware(espImage(),
            new CreateFirmwareRequestDTO("other", "d", "1.0", false, null, false, null, null, "ESP32_S3")));
        assertEquals("ESP32_S3", hardwareProfiles.require("ESP32_S3").getCode());
    }

    @Test
    void theDatabaseRefusesACodeThatIsNotAProfile() {
        assertThrows(Exception.class, () -> {
            device("ghost", DeviceStatus.ACTIVE, "NOT_A_PROFILE", null);
            sync();
        });
    }
}
