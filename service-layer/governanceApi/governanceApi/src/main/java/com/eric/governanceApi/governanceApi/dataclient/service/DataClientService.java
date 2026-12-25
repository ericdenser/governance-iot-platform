package com.eric.governanceApi.governanceApi.dataclient.service;

import java.security.SecureRandom;
import java.text.Normalizer;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.eric.governanceApi.governanceApi.audit.Auditable;
import com.eric.governanceApi.governanceApi.audit.domain.AuditAction;
import com.eric.governanceApi.governanceApi.dataclient.client.CreatedServiceClient;
import com.eric.governanceApi.governanceApi.dataclient.client.DataClientKeycloak;
import com.eric.governanceApi.governanceApi.dataclient.domain.DataClient;
import com.eric.governanceApi.governanceApi.dataclient.dto.CreateDataClientRequest;
import com.eric.governanceApi.governanceApi.dataclient.dto.DataClientCreatedDTO;
import com.eric.governanceApi.governanceApi.dataclient.dto.DataClientDTO;
import com.eric.governanceApi.governanceApi.dataclient.dto.DataClientSecretDTO;
import com.eric.governanceApi.governanceApi.dataclient.repository.DataClientRepository;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroup;
import com.eric.governanceApi.governanceApi.group.service.Groups;
import com.eric.governanceApi.governanceApi.shared.exception.ConflictException;
import com.eric.governanceApi.governanceApi.shared.exception.ErrorCode;
import com.eric.governanceApi.governanceApi.shared.exception.ResourceNotFoundException;
import com.eric.governanceApi.governanceApi.shared.security.CurrentUser;

import lombok.extern.slf4j.Slf4j;

// Admin-only management of data clients (routes guarded in regras-acesso.json)
@Slf4j
@Service
public class DataClientService {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final DataClientRepository repository;
    private final DataClientKeycloak keycloak;
    private final Groups groups;

    public DataClientService(DataClientRepository repository, DataClientKeycloak keycloak, Groups groups) {
        this.repository = repository;
        this.keycloak = keycloak;
        this.groups = groups;
    }

    @Auditable(action = AuditAction.DATA_CLIENT_CREATED, targetType = "DATA_CLIENT", targetIdFromResult = true)
    @Transactional
    public DataClientCreatedDTO create(CreateDataClientRequest request) {
        String name = validName(request.name());
        List<DeviceGroup> scope = scope(request.groupIds());
        if (repository.existsByNameAndEnabledTrue(name)) {
            throw new ConflictException(ErrorCode.DATA_CLIENT_EXISTS, "Já existe um cliente de dados ativo chamado '" + name + "'.");
        }

        CreatedServiceClient kc = keycloak.create(newClientId(name));
        try {
            DataClient client = new DataClient(kc.clientId(), kc.internalId(), kc.serviceAccountSub(), name);
            client.replaceGroups(scope, CurrentUser.id(), CurrentUser.username());
            repository.saveAndFlush(client);
            log.info("Cliente de dados {} criado com {} grupo(s)", kc.clientId(), scope.size());
            return new DataClientCreatedDTO(DataClientDTO.from(client), kc.secret());
        } catch (RuntimeException e) {
            keycloak.delete(kc.internalId());
            throw e;
        }
    }

    @Transactional(readOnly = true)
    public List<DataClientDTO> list() {
        return repository.findAllByOrderByCreatedAtDesc().stream().map(DataClientDTO::from).toList();
    }

    @Transactional(readOnly = true)
    public DataClientDTO get(String clientId) {
        return DataClientDTO.from(find(clientId));
    }

    @Auditable(action = AuditAction.DATA_CLIENT_SCOPE_CHANGED, targetType = "DATA_CLIENT", targetIdArg = 0)
    @Transactional
    public DataClientDTO updateGroups(String clientId, List<String> groupIds) {
        DataClient client = findActive(clientId);
        client.replaceGroups(scope(groupIds), CurrentUser.id(), CurrentUser.username());
        return DataClientDTO.from(client);
    }

    @Auditable(action = AuditAction.DATA_CLIENT_SECRET_ROTATED, targetType = "DATA_CLIENT", targetIdArg = 0)
    @Transactional(readOnly = true)
    public DataClientSecretDTO rotateSecret(String clientId) {
        return new DataClientSecretDTO(keycloak.rotateSecret(findActive(clientId).getKeycloakInternalId()));
    }

    @Auditable(action = AuditAction.DATA_CLIENT_REVOKED, targetType = "DATA_CLIENT", targetIdArg = 0)
    @Transactional
    public void revoke(String clientId) {
        DataClient client = find(clientId);
        client.revoke(CurrentUser.id(), CurrentUser.username());
        // access ends with the projection; if Keycloak is down the reconciler deletes the client later
        try {
            keycloak.delete(client.getKeycloakInternalId());
        } catch (RuntimeException e) {
            log.warn("Cliente de dados {} revogado; o Keycloak não respondeu e será limpo depois: {}", clientId, e.getMessage());
        }
        log.info("Cliente de dados {} revogado", clientId);
    }

    private DataClient find(String clientId) {
        return repository.findByClientId(clientId).orElseThrow(() ->
            new ResourceNotFoundException(ErrorCode.DATA_CLIENT_NOT_FOUND, "Cliente de dados " + clientId + " não encontrado."));
    }

    private DataClient findActive(String clientId) {
        DataClient client = find(clientId);
        if (!client.isEnabled()) {
            throw new ResourceNotFoundException(ErrorCode.DATA_CLIENT_NOT_FOUND, "Cliente de dados " + clientId + " foi revogado.");
        }
        return client;
    }

    private static String validName(String raw) {
        String name = raw == null ? "" : raw.trim();
        if (name.length() < 3 || name.length() > 100) {
            throw new IllegalArgumentException("O nome do cliente de dados precisa ter de 3 a 100 caracteres.");
        }
        return name;
    }

    private List<DeviceGroup> scope(List<String> groupIds) {
        if (groupIds == null || groupIds.isEmpty()) {
            throw new IllegalArgumentException("Escolha ao menos um grupo para o cliente de dados.");
        }
        return new LinkedHashSet<>(groupIds).stream()
                .map(id -> groups.find(id).orElseThrow(() ->
                    new ResourceNotFoundException(ErrorCode.GROUP_NOT_FOUND, "Grupo " + id + " não encontrado.")))
                .toList();
    }

    // data-<slug of the name>-<6 hex>, e.g. data-estacao-bff-3f9a1c
    static String newClientId(String name) {
        String slug = Normalizer.normalize(name, Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toLowerCase().replaceAll("[^a-z0-9]+", "-").replaceAll("(^-|-$)", "");
        if (slug.length() > 40) slug = slug.substring(0, 40).replaceAll("-$", "");
        if (slug.isEmpty()) slug = "client";
        byte[] suffix = new byte[3];
        RANDOM.nextBytes(suffix);
        return "data-" + slug + "-" + HexFormat.of().formatHex(suffix);
    }
}
