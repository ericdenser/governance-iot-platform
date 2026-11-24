package com.eric.governanceApi.governanceApi.firmware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareStatus;
import com.eric.governanceApi.governanceApi.firmware.domain.Firmware;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;
import com.eric.governanceApi.governanceApi.firmware.repository.FirmwareVersionRepository;
import com.eric.governanceApi.governanceApi.firmware.service.FirmwareIntegrityScheduler;
import com.eric.governanceApi.governanceApi.firmware.storage.FirmwareStorageService;
import com.eric.governanceApi.governanceApi.support.Build;

class FirmwareIntegritySchedulerTest {

    private final FirmwareVersionRepository versions = mock(FirmwareVersionRepository.class);
    private final FirmwareStorageService storage = mock(FirmwareStorageService.class);
    private final FirmwareIntegrityScheduler scheduler = new FirmwareIntegrityScheduler(versions, storage);

    private final Firmware fw = Build.firmware("app");
    private final Instant old = Instant.now().minus(Duration.ofDays(3));

    @Test
    void marksAsCorruptedAVersionWhoseBinaryIsGone() {
        FirmwareVersion staged = Build.version(fw, "1.0", FirmwareStatus.STAGED, 0);
        FirmwareVersion deployed = Build.version(fw, "2.0", FirmwareStatus.DEPLOYED, 3);
        when(versions.findAll()).thenReturn(List.of(staged, deployed));
        when(storage.listAllObjects()).thenReturn(Map.of());

        scheduler.checkIntegrity();

        assertEquals(FirmwareStatus.CORRUPTED, staged.getStatus());
        assertEquals(FirmwareStatus.CORRUPTED, deployed.getStatus());
    }

    @Test
    void aDeprecatedVersionWithoutBinaryStaysDeprecated() {
        FirmwareVersion deprecated = Build.version(fw, "1.0", FirmwareStatus.DEPRECATED, 0);
        when(versions.findAll()).thenReturn(List.of(deprecated));
        when(storage.listAllObjects()).thenReturn(Map.of());

        scheduler.checkIntegrity();

        assertEquals(FirmwareStatus.DEPRECATED, deprecated.getStatus());
    }

    @Test
    void restoresACorruptedVersionWhenTheBinaryIsBack() {
        FirmwareVersion neverDeployed = Build.version(fw, "1.0", FirmwareStatus.CORRUPTED, 0);
        FirmwareVersion inUse = Build.version(fw, "2.0", FirmwareStatus.CORRUPTED, 2);
        when(versions.findAll()).thenReturn(List.of(neverDeployed, inUse));
        when(storage.listAllObjects()).thenReturn(Map.of(neverDeployed.getFilename(), old, inUse.getFilename(), old));

        scheduler.checkIntegrity();

        assertEquals(FirmwareStatus.STAGED, neverDeployed.getStatus());
        assertEquals(FirmwareStatus.DEPLOYED, inUse.getStatus());
    }

    @Test
    void deletesOnlyOldFilesThatNoVersionUses() {
        FirmwareVersion known = Build.version(fw, "1.0", FirmwareStatus.STAGED, 0);
        when(versions.findAll()).thenReturn(List.of(known));
        when(storage.listAllObjects()).thenReturn(Map.of(
            known.getFilename(), old,
            "orphan-old.bin", old,
            "orphan-new.bin", Instant.now(),
            "platform/bootloader.bin", old));

        scheduler.cleanupOrphans();

        verify(storage).delete("orphan-old.bin");
        verify(storage, never()).delete(known.getFilename());
        verify(storage, never()).delete("orphan-new.bin");
        verify(storage, never()).delete("platform/bootloader.bin");
    }

    @Test
    void checkingIntegrityNeverDeletesFiles() {
        when(versions.findAll()).thenReturn(List.of());
        when(storage.listAllObjects()).thenReturn(Map.of("orphan-old.bin", old));

        scheduler.checkIntegrity();

        verify(storage, never()).delete(any());
    }
}
