package com.eric.governanceApi.governanceApi.dataclient;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import com.eric.governanceApi.governanceApi.dataclient.client.CreatedServiceClient;
import com.eric.governanceApi.governanceApi.dataclient.client.DataClientKeycloak.KeycloakClientRef;
import com.eric.governanceApi.governanceApi.dataclient.dto.CreateDataClientRequest;
import com.eric.governanceApi.governanceApi.dataclient.service.DataClientReconciler;
import com.eric.governanceApi.governanceApi.dataclient.service.DataClientService;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroup;
import com.eric.governanceApi.governanceApi.support.FlowTest;

// Keycloak clients left behind by failed cleanups or revocations during an outage are removed later
@Import(DataClientReconciler.class)
class DataClientReconcilerTest extends FlowTest {

    @Autowired DataClientService service;
    @Autowired DataClientReconciler reconciler;

    private DeviceGroup farm;

    @BeforeEach
    void setUp() {
        when(dataClientKeycloak.create(anyString())).thenAnswer(call ->
            new CreatedServiceClient(call.getArgument(0), "int-" + call.getArgument(0), "sub-" + call.getArgument(0), "s"));
        farm = group("farm");
    }

    private String create(String name) {
        String id = service.create(new CreateDataClientRequest(name, List.of(farm.getGroupId()))).client().clientId();
        sync();
        return id;
    }

    @Test
    void orphanDataClientIsDeletedOnTheSecondRun() {
        when(dataClientKeycloak.list()).thenReturn(List.of(new KeycloakClientRef("data-lost-a1b2c3", "int-lost")));

        reconciler.reconcile();
        verify(dataClientKeycloak, never()).delete("int-lost");

        reconciler.reconcile();
        verify(dataClientKeycloak).delete("int-lost");
    }

    @Test
    void revokedClientStillInKeycloakIsDeleted() {
        String id = create("Estação");
        org.mockito.Mockito.doThrow(new RuntimeException("down")).doNothing().when(dataClientKeycloak).delete("int-" + id);
        service.revoke(id);
        sync();
        when(dataClientKeycloak.list()).thenReturn(List.of(new KeycloakClientRef(id, "int-" + id)));

        reconciler.reconcile();

        verify(dataClientKeycloak, org.mockito.Mockito.times(2)).delete("int-" + id);
    }

    @Test
    void activeClientIsKept() {
        String id = create("Estação");
        when(dataClientKeycloak.list()).thenReturn(List.of(new KeycloakClientRef(id, "int-" + id)));

        reconciler.reconcile();
        reconciler.reconcile();

        verify(dataClientKeycloak, never()).delete("int-" + id);
    }

    @Test
    void otherClientsAreNeverTouched() {
        when(dataClientKeycloak.list()).thenReturn(List.of(
                new KeycloakClientRef("iot-bff", "k1"),
                new KeycloakClientRef("285b7c31-6cf1-45d9-8bd3-2d10b8abd341", "k2"),
                new KeycloakClientRef("data-manual", "k3")));

        reconciler.reconcile();
        reconciler.reconcile();

        verify(dataClientKeycloak, never()).delete(anyString());
    }
}
