package com.eric.governanceApi.governanceApi.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.eric.governanceApi.governanceApi.access.service.AccessSnapshot;
import com.eric.governanceApi.governanceApi.access.service.AccessSnapshots;
import com.eric.governanceApi.governanceApi.dataclient.domain.DataClient;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.firmware.domain.Firmware;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareStatus;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroup;
import com.eric.governanceApi.governanceApi.group.domain.GroupRole;
import com.eric.governanceApi.governanceApi.support.FlowTest;

// Two farms: each person and each data client sees exactly the devices of its groups
class AccessSnapshotsFlowTest extends FlowTest {

    @Autowired AccessSnapshots snapshots;

    private DeviceGroup farm1;
    private DeviceGroup farm2;
    private Device d1, d2, d3, d4;
    private AccessSnapshot snap;

    private void dataClient(String sub, List<DeviceGroup> groups, boolean revoked) {
        DataClient c = new DataClient("data-" + sub, "int-" + sub, sub, "Client " + sub);
        c.replaceGroups(groups, "admin-1", "admin");
        if (revoked) c.revoke("admin-1", "admin");
        em.persist(c);
    }

    @BeforeEach
    void twoFarms() {
        Firmware fw = firmware("station", "ESP32_S3", null);
        FirmwareVersion v1 = version(fw, "1.0.0", FirmwareStatus.DEPLOYED);
        farm1 = group("farm1");
        farm2 = group("farm2");
        d1 = device("d1", DeviceStatus.ACTIVE, "ESP32_S3", v1);
        d2 = device("d2", DeviceStatus.REVOKED, "ESP32_S3", null);
        d3 = device("d3", DeviceStatus.ACTIVE, "LINUX_ARM64", null);
        d4 = device("d4", DeviceStatus.ACTIVE, "ESP32_S3", null);
        join(d1, farm1);
        join(d2, farm1);
        join(d3, farm2);
        assign("ana", farm1, GroupRole.VIEWER);
        assign("bia", farm2, GroupRole.OWNER);
        dataClient("sub-svc", List.of(farm1, farm2), false);
        dataClient("sub-old", List.of(farm1), true);
        sync();
        snap = snapshots.build();
    }

    @Test
    void eachUserSeesOnlyTheDevicesOfTheirFarm() {
        assertEquals(Set.of(d1.getDeviceId(), d2.getDeviceId()), snap.devicesBySub().get("ana"));
        assertEquals(Set.of(d3.getDeviceId()), snap.devicesBySub().get("bia"));
        assertFalse(snap.devicesBySub().containsKey("caio"));
    }

    @Test
    void aDataClientSeesEveryGroupInItsScopeAndARevokedOneNothing() {
        assertEquals(Set.of(d1.getDeviceId(), d2.getDeviceId(), d3.getDeviceId()), snap.devicesBySub().get("sub-svc"));
        assertFalse(snap.devicesBySub().containsKey("sub-old"));
    }

    @Test
    void aRevokedDeviceStaysVisibleAndIsMarked() {
        assertEquals("true", snap.deviceFields().get(d2.getDeviceId()).get("revoked"));
        assertEquals("false", snap.deviceFields().get(d1.getDeviceId()).get("revoked"));
    }

    @Test
    void deviceFieldsCarryNameHardwareFirmwareAndGroups() {
        Map<String, String> f = snap.deviceFields().get(d1.getDeviceId());
        assertEquals("d1", f.get("name"));
        assertEquals("ESP32_S3", f.get("chip"));
        assertEquals("1.0.0", f.get("firmwareVersion"));
        assertEquals(farm1.getGroupId(), f.get("groups"));
        assertEquals("", snap.deviceFields().get(d3.getDeviceId()).get("firmwareVersion"));
    }

    @Test
    void aDeviceInNoGroupIsStillListedButVisibleToNobody() {
        assertTrue(snap.deviceFields().containsKey(d4.getDeviceId()));
        assertTrue(snap.devicesBySub().values().stream().noneMatch(s -> s.contains(d4.getDeviceId())));
    }
}
