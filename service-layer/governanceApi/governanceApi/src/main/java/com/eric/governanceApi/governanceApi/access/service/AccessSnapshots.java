package com.eric.governanceApi.governanceApi.access.service;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.eric.governanceApi.governanceApi.dataclient.service.DataClients;
import com.eric.governanceApi.governanceApi.device.service.DeviceCard;
import com.eric.governanceApi.governanceApi.device.service.Devices;
import com.eric.governanceApi.governanceApi.group.service.Groups;

// Builds the access picture from the database: people by their group roles, data clients by their scope
@Service
public class AccessSnapshots {

    private final Groups groups;
    private final Devices devices;
    private final DataClients dataClients;

    public AccessSnapshots(Groups groups, Devices devices, DataClients dataClients) {
        this.groups = groups;
        this.devices = devices;
        this.dataClients = dataClients;
    }

    @Transactional(readOnly = true)
    public AccessSnapshot build() {
        Map<String, Set<String>> devicesInGroup = groups.deviceIdsByGroup();

        Map<String, Set<String>> devicesBySub = new HashMap<>();
        addSubjects(devicesBySub, groups.groupIdsByUser(), devicesInGroup);
        addSubjects(devicesBySub, dataClients.groupIdsByActiveClient(), devicesInGroup);

        Map<String, Set<String>> groupsOfDevice = new HashMap<>();
        devicesInGroup.forEach((group, ids) ->
            ids.forEach(id -> groupsOfDevice.computeIfAbsent(id, k -> new TreeSet<>()).add(group)));

        Map<String, Map<String, String>> fields = new HashMap<>();
        for (DeviceCard c : devices.cards()) {
            fields.put(c.deviceId(), Map.of(
                "name", c.name() == null ? "" : c.name(),
                "chip", c.chip() == null ? "" : c.chip(),
                "firmwareVersion", c.firmwareVersion() == null ? "" : c.firmwareVersion(),
                "groups", String.join(",", groupsOfDevice.getOrDefault(c.deviceId(), new TreeSet<>())),
                "revoked", String.valueOf(c.revoked())));
        }
        return new AccessSnapshot(devicesBySub, fields);
    }

    // Subjects whose groups hold no device are left out
    private static void addSubjects(Map<String, Set<String>> out, Map<String, Set<String>> groupsBySub,
                                    Map<String, Set<String>> devicesInGroup) {
        groupsBySub.forEach((sub, groupIds) -> {
            Set<String> visible = new HashSet<>();
            for (String g : groupIds) visible.addAll(devicesInGroup.getOrDefault(g, Set.of()));
            if (!visible.isEmpty()) out.computeIfAbsent(sub, k -> new HashSet<>()).addAll(visible);
        });
    }
}
