package com.eric.governanceApi.governanceApi.hardware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockMultipartFile;

import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.hardware.domain.HardwareFamily;
import com.eric.governanceApi.governanceApi.hardware.domain.HardwareFile;
import com.eric.governanceApi.governanceApi.hardware.dto.HardwareProfileDTO;
import com.eric.governanceApi.governanceApi.hardware.dto.HardwareProfileRequest;
import com.eric.governanceApi.governanceApi.hardware.service.HardwareProfileService;
import com.eric.governanceApi.governanceApi.shared.exception.ConflictException;
import com.eric.governanceApi.governanceApi.support.FlowTest;
import com.eric.governanceApi.governanceApi.support.TestAuth;

// What an admin can do with the hardware catalog, and what protects hardware already in use
class HardwareProfileAdminFlowTest extends FlowTest {

    @Autowired HardwareProfileService service;

    @BeforeEach
    void asAdmin() {
        TestAuth.admin("admin-1");
    }

    private static HardwareProfileRequest classicEsp32(String code, List<String> commands, boolean withLayout) {
        return new HardwareProfileRequest(code, "ESP32 DevKit", HardwareFamily.ESP_IDF, commands,
            0, null, withLayout ? 0x1000 : null, 0x8000, 0x9000, 0x5000, 0xe000, 0x10000, null,
            true, 70.0, true);
    }

    private static HardwareProfileRequest linux(String code, String label, HardwareFamily family) {
        return new HardwareProfileRequest(code, label, family, List.of("UPDATE", "REBOOT"),
            null, 62, null, null, null, null, null, null, family == HardwareFamily.ESP8266 ? 0x200000 : null,
            false, 85.0, true);
    }

    private static MockMultipartFile file(byte[] bytes) {
        return new MockMultipartFile("file", "x.bin", "application/octet-stream", bytes);
    }

    private static byte[] bootloader(int chipId) {
        byte[] b = new byte[0x6000];
        b[0] = (byte) 0xE9;
        b[12] = (byte) chipId;
        return b;
    }

    @Test
    void anAdminRegistersANewHardwareWithItsFlashLayout() {
        HardwareProfileDTO created = service.create(classicEsp32("ESP32", List.of("update", "REBOOT", "UPDATE"), true));

        assertEquals(List.of("UPDATE", "REBOOT"), created.commands());
        assertEquals(0x1000, created.bootloaderOffset());
        assertEquals(0, created.usage());
        assertFalse(created.hasBootloader());
        assertTrue(service.list().stream().anyMatch(p -> p.code().equals("ESP32")));
    }

    @Test
    void anIncompleteOrDuplicateHardwareIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> service.create(classicEsp32("ESP32", List.of("UPDATE"), false)));
        assertThrows(IllegalArgumentException.class, () -> service.create(classicEsp32("ESP32", List.of("FORMAT"), true)));
        assertThrows(ConflictException.class, () -> service.create(classicEsp32("ESP32_S3", List.of("UPDATE"), true)));
    }

    @Test
    void hardwareInUseKeepsItsFamilyAndCannotBeDeleted() {
        device("d1", DeviceStatus.ACTIVE, "LINUX_ARM64", null);
        sync();

        assertThrows(ConflictException.class,
            () -> service.update("LINUX_ARM64", linux(null, "Linux ARM64", HardwareFamily.ESP8266)));
        assertEquals("Raspberry Pi", service.update("LINUX_ARM64", linux(null, "Raspberry Pi", HardwareFamily.LINUX)).label());
        assertThrows(ConflictException.class, () -> service.delete("LINUX_ARM64"));
    }

    @Test
    void unusedHardwareIsDeletedWithItsFiles() {
        service.create(linux("LINUX_AMD64", "Linux x86_64", HardwareFamily.LINUX));
        when(storage.exists(HardwareFile.BOOTLOADER.keyFor("LINUX_AMD64"))).thenReturn(true);

        service.delete("LINUX_AMD64");

        assertFalse(service.list().stream().anyMatch(p -> p.code().equals("LINUX_AMD64")));
        verify(storage).delete(HardwareFile.BOOTLOADER.keyFor("LINUX_AMD64"));
    }

    @Test
    void theBootloaderMustBeForTheChipOfTheHardware() throws Exception {
        service.create(classicEsp32("ESP32", List.of("UPDATE"), true));

        assertThrows(IllegalArgumentException.class, () -> service.uploadFile("ESP32", "bootloader", file(bootloader(9))));
        verify(storage, never()).store(any(), any(), anyLong());

        service.uploadFile("ESP32", "bootloader", file(bootloader(0)));
        verify(storage).store(eq("platform/profiles/ESP32/bootloader.bin"), any(), anyLong());
    }

    @Test
    void thePartitionTableMustLookLikeOne() throws Exception {
        assertThrows(IllegalArgumentException.class,
            () -> service.uploadFile("ESP32_S3", "partition-table", file(new byte[3072])));

        byte[] table = new byte[3072];
        table[0] = (byte) 0xAA;
        table[1] = 0x50;
        service.uploadFile("ESP32_S3", "partition-table", file(table));
        verify(storage).store(eq("platform/profiles/ESP32_S3/partition-table.bin"), any(), anyLong());
    }

    @Test
    void onlyEspIdfHardwareTakesFlashFiles() {
        assertThrows(IllegalArgumentException.class,
            () -> service.uploadFile("LINUX_ARM64", "bootloader", file(bootloader(0))));
        assertThrows(IllegalArgumentException.class,
            () -> service.uploadFile("ESP32_S3", "firmware", file(bootloader(9))));
    }

    @Test
    void aProfileOnlyHasTheFilesSentToIt() {
        when(storage.exists("platform/profiles/ESP32_S3/bootloader.bin")).thenReturn(true);
        when(storage.exists("platform/partition-table.bin")).thenReturn(true);

        HardwareProfileDTO s3 = service.get("ESP32_S3");

        assertTrue(s3.hasBootloader());
        assertFalse(s3.hasPartitionTable());
    }

    @Test
    void profileFilesLiveWhereTheOrphanCleanupDoesNotLook() {
        for (HardwareFile f : HardwareFile.values()) assertTrue(f.keyFor("ANY").startsWith("platform/"));
    }
}
