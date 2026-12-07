package com.eric.governanceApi.governanceApi.dataclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.eric.governanceApi.governanceApi.dataclient.client.CreatedServiceClient;
import com.eric.governanceApi.governanceApi.dataclient.dto.CreateDataClientRequest;
import com.eric.governanceApi.governanceApi.dataclient.dto.DataClientCreatedDTO;
import com.eric.governanceApi.governanceApi.dataclient.dto.DataClientDTO;
import com.eric.governanceApi.governanceApi.dataclient.dto.GroupRef;
import com.eric.governanceApi.governanceApi.dataclient.service.DataClientService;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroup;
import com.eric.governanceApi.governanceApi.shared.exception.ConflictException;
import com.eric.governanceApi.governanceApi.shared.exception.ResourceNotFoundException;
import com.eric.governanceApi.governanceApi.support.FlowTest;

// The admin registers user projects that read the devices of some groups
class DataClientFlowTest extends FlowTest {

    @Autowired DataClientService service;
    @Autowired com.eric.governanceApi.governanceApi.group.service.GroupService groupService;

    private DeviceGroup farm1;
    private DeviceGroup farm2;

    @BeforeEach
    void keycloakAnswers() {
        when(dataClientKeycloak.create(anyString())).thenAnswer(call ->
            new CreatedServiceClient(call.getArgument(0), "int-1", "sub-1", "s3cr3t"));
        farm1 = group("farm1");
        farm2 = group("farm2");
    }

    private Set<String> groupIds(DataClientDTO c) {
        return c.groups().stream().map(GroupRef::groupId).collect(Collectors.toSet());
    }

    private DataClientCreatedDTO create(String name, DeviceGroup... groups) {
        return service.create(new CreateDataClientRequest(name,
                java.util.Arrays.stream(groups).map(DeviceGroup::getGroupId).toList()));
    }

    @Test
    void createStoresTheClientWithItsGroupsAndShowsTheSecretOnce() {
        DataClientCreatedDTO created = create("Estação BFF", farm1, farm2);
        sync();

        assertEquals("s3cr3t", created.clientSecret());
        assertTrue(created.client().clientId().matches("^data-estacao-bff-[0-9a-f]{6}$"), created.client().clientId());
        assertEquals(Set.of(farm1.getGroupId(), farm2.getGroupId()), groupIds(created.client()));
        DataClientDTO listed = service.list().get(0);
        assertEquals(created.client().clientId(), listed.clientId());
        assertTrue(listed.enabled());
    }

    @Test
    void anUnknownGroupIsRejectedBeforeTouchingKeycloak() {
        assertThrows(ResourceNotFoundException.class,
                () -> service.create(new CreateDataClientRequest("Estação", List.of("nope"))));
        verifyNoInteractions(dataClientKeycloak);
    }

    @Test
    void anEmptyScopeIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> service.create(new CreateDataClientRequest("Estação", List.of())));
        verifyNoInteractions(dataClientKeycloak);
    }

    @Test
    void aSecondActiveClientWithTheSameNameConflicts() {
        create("Estação", farm1);
        sync();

        assertThrows(ConflictException.class, () -> create("Estação", farm2));
    }

    @Test
    void updateGroupsReplacesTheScope() {
        String clientId = create("Estação", farm1, farm2).client().clientId();
        sync();

        DataClientDTO updated = service.updateGroups(clientId, List.of(farm2.getGroupId()));
        sync();

        assertEquals(Set.of(farm2.getGroupId()), groupIds(updated));
        assertEquals(Set.of(farm2.getGroupId()), groupIds(service.get(clientId)));
    }

    @Test
    void rotateSecretOfARevokedClientIsNotFound() {
        String clientId = create("Estação", farm1).client().clientId();
        service.revoke(clientId);
        sync();

        assertThrows(ResourceNotFoundException.class, () -> service.rotateSecret(clientId));
    }

    @Test
    void revokeDeletesTheKeycloakClientAndKeepsTheRecord() {
        String clientId = create("Estação", farm1).client().clientId();
        sync();

        service.revoke(clientId);
        sync();

        verify(dataClientKeycloak).delete("int-1");
        DataClientDTO revoked = service.get(clientId);
        assertFalse(revoked.enabled());
        assertEquals("admin-1-name", revoked.revokedByUsername());
        assertThrows(ConflictException.class, () -> service.revoke(clientId));
    }

    @Test
    void revokeSucceedsWhenKeycloakIsDown() {
        String clientId = create("Estação", farm1).client().clientId();
        sync();
        org.mockito.Mockito.doThrow(new com.eric.governanceApi.governanceApi.shared.exception.InfrastructureException(
                com.eric.governanceApi.governanceApi.shared.exception.ErrorCode.KEYCLOAK_CLIENT_ERROR, "down"))
                .when(dataClientKeycloak).delete("int-1");

        service.revoke(clientId);
        sync();

        assertFalse(service.get(clientId).enabled());
    }

    @Test
    void groupUsedByADataClientCannotBeDeleted() {
        create("Estação", farm1);
        sync();

        ConflictException e = assertThrows(ConflictException.class, () -> { groupService.deleteGroup(farm1.getGroupId()); sync(); });
        assertEquals(com.eric.governanceApi.governanceApi.shared.exception.ErrorCode.GROUP_IN_USE_BY_DATA_CLIENT, e.getErrorCode());
    }

    @Test
    void aRevokedClientDoesNotHoldItsGroups() {
        String clientId = create("Estação", farm1).client().clientId();
        sync();
        service.revoke(clientId);
        sync();

        groupService.deleteGroup(farm1.getGroupId());
        sync();
    }

    @Test
    void createdClientIsTheAuditTarget() {
        DataClientCreatedDTO created = create("Estação", farm1);
        assertEquals(created.client().clientId(), created.auditTargetId());
    }

    @Test
    void aFailedSaveRemovesTheClientJustCreatedInKeycloak() {
        when(dataClientKeycloak.create(anyString())).thenAnswer(call ->
            new CreatedServiceClient(call.getArgument(0), "int-dup", "sub-1", "x"));
        create("Primeiro", farm1);
        sync();

        // same service account sub violates the unique index
        assertThrows(RuntimeException.class, () -> { create("Segundo", farm1); sync(); });
        verify(dataClientKeycloak).delete("int-dup");
    }

    @Test
    void aNameWithoutLettersStillGetsAClientId() {
        String clientId = create("!!!", farm1).client().clientId();
        assertTrue(clientId.matches("^data-client-[0-9a-f]{6}$"), clientId);
        verify(dataClientKeycloak).create(any());
    }
}
