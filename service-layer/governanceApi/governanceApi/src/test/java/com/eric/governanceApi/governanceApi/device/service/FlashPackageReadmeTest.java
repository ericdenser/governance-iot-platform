package com.eric.governanceApi.governanceApi.device.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.eric.governanceApi.governanceApi.hardware.domain.HardwareProfile;
import com.eric.governanceApi.governanceApi.support.Build;

// The flash instructions of an install package follow the addresses of its hardware profile
class FlashPackageReadmeTest {

    private static HardwareProfile layout(String code, int bootloader) {
        HardwareProfile hw = Build.profile("ESP32_S3");
        hw.setCode(code);
        hw.setLabel(code);
        hw.setBootloaderOffset(bootloader);
        hw.setPartitionTableOffset(0x8000);
        hw.setNvsOffset(0x9000);
        hw.setOtadataOffset(0xe000);
        hw.setAppOffset(0x10000);
        return hw;
    }

    @Test
    void theEsp32S3PackageKeepsTheAddressesItAlwaysHad() {
        String readme = FlashPackageService.espIdfReadme("dev", "tok", "prov.bin", layout("ESP32-S3", 0x0));

        assertTrue(readme.contains("0x0      bootloader.bin"));
        assertTrue(readme.contains("0x8000   partition-table.bin"));
        assertTrue(readme.contains("0x9000   nvs_device.bin"));
        assertTrue(readme.contains("0xe000   ota_data_initial.bin"));
        assertTrue(readme.contains("0x10000  prov.bin"));
        assertFalse(readme.contains("ECC"));
    }

    @Test
    void aClassicEsp32PutsTheBootloaderAt0x1000() {
        String readme = FlashPackageService.espIdfReadme("dev", "tok", "prov.bin", layout("ESP32", 0x1000));

        assertTrue(readme.contains("0x1000   bootloader.bin"));
        assertTrue(readme.contains("Bootloader       -> 0x1000"));
    }

    @Test
    void theEsp8266PackageUsesTheFileSystemAddressOfTheProfile() {
        String readme = FlashPackageService.esp8266Readme("dev", "tok", "app.bin", FlashPackageService.hex(0x200000));

        assertTrue(readme.contains("0x200000 littlefs.bin"));
    }
}
