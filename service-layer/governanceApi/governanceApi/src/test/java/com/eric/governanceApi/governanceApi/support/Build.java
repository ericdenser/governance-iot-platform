package com.eric.governanceApi.governanceApi.support;

import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.device.domain.TargetChip;
import com.eric.governanceApi.governanceApi.command.domain.CommandStatus;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareStatus;
import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.firmware.domain.Firmware;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;

// In-memory entities for tests; nothing here touches the database
public final class Build {

    private Build() {}

    public static Firmware firmware(String name) {
        Firmware fw = new Firmware();
        fw.setFirmwareId("fw-" + name);
        fw.setFirmwareName(name);
        fw.setTargetChip(TargetChip.ESP32_S3);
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
