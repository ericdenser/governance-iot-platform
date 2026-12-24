package com.eric.governanceApi.governanceApi.device;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.util.ReflectionTestUtils;

import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareStatus;
import com.eric.governanceApi.governanceApi.shared.exception.ResourceNotFoundException;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;
import com.eric.governanceApi.governanceApi.device.domain.ProvisioningToken;
import com.eric.governanceApi.governanceApi.device.dto.GenerateFlashPackageRequest;
import com.eric.governanceApi.governanceApi.firmware.repository.FirmwareVersionRepository;
import com.eric.governanceApi.governanceApi.firmware.service.FirmwareVersions;
import com.eric.governanceApi.governanceApi.device.service.DeviceProvisioningService;
import com.eric.governanceApi.governanceApi.firmware.storage.FirmwareStorageService;
import com.eric.governanceApi.governanceApi.device.service.FlashPackageService;
import com.eric.governanceApi.governanceApi.device.service.FlashPackageService.GeneratedPackage;
import com.eric.governanceApi.governanceApi.support.Build;

// The zip a Linux device is installed from
@ExtendWith(OutputCaptureExtension.class)
class LinuxInstallPackageTest {

    private static final byte[] AGENT = "fake gov-linux binary".getBytes(StandardCharsets.UTF_8);

    private final DeviceProvisioningService provisioning = mock(DeviceProvisioningService.class);
    private final FirmwareVersionRepository versions = mock(FirmwareVersionRepository.class);
    private final FirmwareStorageService storage = mock(FirmwareStorageService.class);
    private final FlashPackageService service = new FlashPackageService(provisioning, new FirmwareVersions(versions), storage,
        Build.hardwareProfiles());

    private final GenerateFlashPackageRequest request =
        new GenerateFlashPackageRequest("gateway-1", null, null, null, "LINUX_ARM64", null, null);
    private ProvisioningToken token;

    @BeforeEach
    void serverConfiguredWithAProvisioningFirmware() {
        ReflectionTestUtils.setField(service, "linuxMqttUri", "mqtt://broker.example:1883");
        ReflectionTestUtils.setField(service, "linuxKeycloakUrl", "http://keycloak.example:8080");
        ReflectionTestUtils.setField(service, "linuxKeycloakRealm", "IOT-REALM");
        ReflectionTestUtils.setField(service, "linuxApiUrl", "http://api.example:8082");

        FirmwareVersion agent = Build.version(Build.firmware("gov-linux"), "1.4.0", FirmwareStatus.STAGED, 0);
        when(versions.findFirstByFirmware_ProvisioningFirmwareTrueAndFirmware_TargetChipOrderByUploadedAtDesc(
            "LINUX_ARM64")).thenReturn(Optional.of(agent));
        when(storage.open(agent.getFilename())).thenAnswer(call -> new ByteArrayInputStream(AGENT));

        Device device = Build.device("33333333-3333-3333-3333-333333333333", DeviceStatus.PENDING);
        token = new ProvisioningToken(device, 3600);
        when(provisioning.registerDevice(any())).thenReturn(token);
    }

    private static Map<String, byte[]> unzip(byte[] zip) throws Exception {
        Map<String, byte[]> files = new LinkedHashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry e = in.getNextEntry(); e != null; e = in.getNextEntry()) {
                files.put(e.getName(), in.readAllBytes());
            }
        }
        return files;
    }

    private static String text(Map<String, byte[]> files, String name) {
        return new String(files.get(name), StandardCharsets.UTF_8);
    }

    @Test
    void thePackageHasTheAgentTheConfigTheServiceAndTheInstaller() throws Exception {
        GeneratedPackage pkg = service.generatePackage(request);
        Map<String, byte[]> files = unzip(pkg.zip());

        assertEquals("33333333-3333-3333-3333-333333333333", pkg.deviceId());
        assertTrue(files.keySet().containsAll(
            java.util.List.of("gov-linux", "config", "governance.service", "install.sh", "uninstall.sh", "README.txt")));
        assertArrayEquals(AGENT, files.get("gov-linux"));
    }

    @Test
    void theTokenOfThePackageNeverGoesToTheLog(CapturedOutput log) throws Exception {
        service.generatePackage(request);

        assertTrue(log.getAll().contains("33333333-3333-3333-3333-333333333333"));
        assertFalse(log.getAll().contains(token.getToken()));
    }

    @Test
    void theConfigPointsTheDeviceToThePlatform() throws Exception {
        String config = text(unzip(service.generatePackage(request).zip()), "config");

        assertTrue(config.contains("mqtt_broker_uri = mqtt://broker.example:1883"));
        assertTrue(config.contains("keycloak_url    = http://keycloak.example:8080"));
        assertTrue(config.contains("keycloak_realm  = IOT-REALM"));
        assertTrue(config.contains("api_url         = http://api.example:8082"));
    }

    @Test
    void theInstallerCarriesTheIdentityOfThisDeviceOnly() throws Exception {
        String install = text(unzip(service.generatePackage(request).zip()), "install.sh");

        assertTrue(install.startsWith("#!/bin/sh"));
        assertTrue(install.contains("crypto_store device_id  \"33333333-3333-3333-3333-333333333333\""));
        assertTrue(install.contains("crypto_store prov_token \"" + token.getToken() + "\""));
        assertTrue(install.contains("main_store   fw_version \"1.4.0\""));
    }

    @Test
    void theInstallerAsksForSudoChecksTheArchitectureAndReportsTheRegistration() throws Exception {
        String install = text(unzip(service.generatePackage(request).zip()), "install.sh");

        assertTrue(install.contains("exec sudo sh \"$0\""));
        assertTrue(install.contains("od -An -tu2 -j18 -N2"));
        assertTrue(install.contains("install -m 755 \"$HERE/uninstall.sh\" /usr/local/sbin/governance-uninstall"));
        assertTrue(install.contains("activation: device registered"));
        assertTrue(install.contains("date '+%Y-%m-%d %H:%M:%S'"));
    }

    @Test
    void theUninstallerRemovesEverythingTheInstallerCreated() throws Exception {
        String uninstall = text(unzip(service.generatePackage(request).zip()), "uninstall.sh");

        assertTrue(uninstall.startsWith("#!/bin/sh"));
        assertTrue(uninstall.contains("systemctl disable --now governance"));
        assertTrue(uninstall.contains("rm -f /etc/systemd/system/governance.service"));
        assertTrue(uninstall.contains("rm -rf /var/lib/governance"));
        assertTrue(uninstall.contains("rm -f /usr/local/bin/gov-linux /usr/local/sbin/governance-uninstall"));
        assertTrue(uninstall.contains("userdel governance"));
    }

    @Test
    void theServiceRunsAsAnUnprivilegedUser() throws Exception {
        String unit = text(unzip(service.generatePackage(request).zip()), "governance.service");

        assertTrue(unit.contains("User=governance"));
        assertTrue(unit.contains("NoNewPrivileges=true"));
        assertTrue(unit.contains("Restart=always"));
    }

    @Test
    void noDeviceIsRegisteredWhenTheServerHasNoAddressesConfigured() {
        ReflectionTestUtils.setField(service, "linuxApiUrl", "");

        assertThrows(IllegalArgumentException.class, () -> service.generatePackage(request));
        verify(provisioning, never()).registerDevice(any());
    }

    @Test
    void noDeviceIsRegisteredWithoutAProvisioningFirmware() {
        when(versions.findFirstByFirmware_ProvisioningFirmwareTrueAndFirmware_TargetChipOrderByUploadedAtDesc(
            "LINUX_ARM64")).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class, () -> service.generatePackage(request));
        verify(provisioning, never()).registerDevice(any());
    }

    @Test
    void aBackupNetworkIsRefusedOutsideEspIdf() {
        GenerateFlashPackageRequest withBackup =
            new GenerateFlashPackageRequest("gateway-1", null, null, null, "LINUX_ARM64", "spare", "12345678");

        assertThrows(IllegalArgumentException.class, () -> service.generatePackage(withBackup));
        verify(provisioning, never()).registerDevice(any());
    }
}
