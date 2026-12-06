package com.eric.governanceApi.governanceApi.dataclient;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.eric.governanceApi.governanceApi.dataclient.domain.DataClient;
import com.eric.governanceApi.governanceApi.dataclient.service.DataClients;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroup;
import com.eric.governanceApi.governanceApi.support.FlowTest;

// A data client reads the groups in its scope while it is active
class DataClientSchemaFlowTest extends FlowTest {

    @Autowired DataClients dataClients;

    private DataClient client(String sub, List<DeviceGroup> groups) {
        DataClient c = new DataClient("data-" + sub, "int-" + sub, sub, "Client " + sub);
        c.replaceGroups(groups, "admin-1", "admin");
        return em.persist(c);
    }

    @Test
    void activeClientsMapToTheirGroupUuids() {
        DeviceGroup farm1 = group("farm1");
        DeviceGroup farm2 = group("farm2");
        client("sub-active", List.of(farm1, farm2));
        client("sub-old", List.of(farm1)).revoke("admin-1", "admin");
        sync();

        assertEquals(Map.of("sub-active", Set.of(farm1.getGroupId(), farm2.getGroupId())),
                dataClients.groupIdsByActiveClient());
    }

    @Test
    void deletingAGroupDropsItFromTheScope() {
        DeviceGroup farm1 = group("farm1");
        DeviceGroup farm2 = group("farm2");
        client("sub-1", List.of(farm1, farm2));
        sync();

        em.getEntityManager().createNativeQuery("DELETE FROM device_group WHERE id = " + farm2.getId()).executeUpdate();
        sync();

        assertEquals(Map.of("sub-1", Set.of(farm1.getGroupId())), dataClients.groupIdsByActiveClient());
    }
}
