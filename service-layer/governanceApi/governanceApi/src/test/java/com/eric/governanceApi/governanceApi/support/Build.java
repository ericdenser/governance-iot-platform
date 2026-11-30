package com.eric.governanceApi.governanceApi.support;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Optional;

import com.eric.governanceApi.governanceApi.hardware.domain.HardwareFamily;
import com.eric.governanceApi.governanceApi.hardware.domain.HardwareProfile;
import com.eric.governanceApi.governanceApi.hardware.repository.HardwareProfileRepository;
import com.eric.governanceApi.governanceApi.hardware.service.HardwareProfiles;
import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.command.domain.CommandStatus;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareStatus;
import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.firmware.domain.Firmware;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;

// In-memory entities for tests; nothing here touches the database
public final class Build {

    // Same rows as the V9 migration seeds
    public static HardwareProfile profile(String code) {
        HardwareProfile p = new HardwareProfile();
        p.setCode(code);
        p.setActive(true);
        switch (code) {
            case "ESP32_S3" -> { p.setLabel("ESP32-S3"); p.setFamily(HardwareFamily.ESP_IDF);
                p.setCommands("UPDATE,REBOOT,DEEP_SLEEP,FIRMWARE_ROLLBACK"); p.setImageChipId(9); p.setWifiInPackage(true); }
            case "ESP8266" -> { p.setLabel("ESP8266"); p.setFamily(HardwareFamily.ESP8266);
                p.setCommands("UPDATE"); p.setFsOffset(0x200000); p.setWifiInPackage(true); }
            case "LINUX_ARM64" -> { p.setLabel("Linux ARM64"); p.setFamily(HardwareFamily.LINUX);
                p.setCommands("UPDATE,REBOOT,FIRMWARE_ROLLBACK"); p.setElfMachine(183); p.setWifiInPackage(false); }
            default -> throw new IllegalArgumentException(code);
        }
        return p;
    }

    public static HardwareProfiles hardwareProfiles() {
        HardwareProfileRepository repository = mock(HardwareProfileRepository.class);
        when(repository.findById(any())).thenAnswer(call -> {
            String code = call.getArgument(0);
            return java.util.List.of("ESP32_S3", "ESP8266", "LINUX_ARM64").contains(code)
                ? Optional.of(profile(code)) : Optional.empty();
        });
        return new HardwareProfiles(repository);
    }


    private Build() {}

    public static Firmware firmware(String name) {
        Firmware fw = new Firmware();
        fw.setFirmwareId("fw-" + name);
        fw.setFirmwareName(name);
        fw.setTargetChip("ESP32_S3");
        return fw;
    }

    public static FirmwareVersion version(Firmware fw, String version, FirmwareStatus status, int deployCount) {
        FirmwareVersion v = new FirmwareVersion();
        v.setFirmwareVersionId("ver-" + fw.getFirmwareName() + "-" + version);
        v.setFirmware(fw);
        v.setVersion(version);
        v.setSha256("sha-" + version);
        v.setFilename("firmware_v" + version + ".bin");
        v.setStatus(status);
        v.setDeployCount(deployCount);
        fw.getVersions().add(v);
        return v;
    }

    public static Device device(String deviceId, DeviceStatus status) {
        Device d = new Device();
        d.setDeviceId(deviceId);
        d.setName("name-" + deviceId);
        d.setStatus(status);
        return d;
    }

    public static CommandRecord pending(Device device, DeviceCommands type, String targetVersionId) {
        CommandRecord r = new CommandRecord();
        r.setCommandType(type);
        r.setStatus(CommandStatus.PENDING);
        r.setTargetVersionId(targetVersionId);
        device.addCommandRecord(r);
        return r;
    }
}
