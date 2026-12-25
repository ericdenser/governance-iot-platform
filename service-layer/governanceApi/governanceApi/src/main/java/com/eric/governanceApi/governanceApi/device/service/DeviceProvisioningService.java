package com.eric.governanceApi.governanceApi.device.service;

import com.eric.governanceApi.governanceApi.shared.web.LogContext;
import com.eric.governanceApi.governanceApi.hardware.service.HardwareProfiles;
import com.eric.governanceApi.governanceApi.shared.security.CurrentUser;
import com.eric.governanceApi.governanceApi.device.client.KeycloakDeviceClientService;

import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.eric.governanceApi.governanceApi.audit.Auditable;
import com.eric.governanceApi.governanceApi.audit.domain.AuditAction;
import com.eric.governanceApi.governanceApi.shared.exception.ErrorCode;
import com.eric.governanceApi.governanceApi.shared.exception.ConflictException;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.shared.exception.ResourceNotFoundException;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroup;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;
import com.eric.governanceApi.governanceApi.device.domain.ProvisioningToken;
import com.eric.governanceApi.governanceApi.device.dto.DeviceRegistrationRequest;
import com.eric.governanceApi.governanceApi.device.dto.RegisterDeviceRequest;
import com.eric.governanceApi.governanceApi.device.dto.CreatedKeycloakClient;
import com.eric.governanceApi.governanceApi.device.dto.DeviceCredentialsDTO;
import com.eric.governanceApi.governanceApi.device.dto.PendingDeviceDTO;
import com.eric.governanceApi.governanceApi.device.repository.DeviceRepository;
import com.eric.governanceApi.governanceApi.firmware.service.FirmwareVersions;
import com.eric.governanceApi.governanceApi.device.repository.ProvisioningTokenRepository;
import com.eric.governanceApi.governanceApi.group.service.Groups;
import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
public class DeviceProvisioningService {

    private final DeviceRepository deviceRepository;
    private final ProvisioningTokenRepository tokenRepository;
    private final FirmwareVersions firmwareVersions;
    private final Groups groups;
    private final KeycloakDeviceClientService keycloakDeviceClientService;
    private final HardwareProfiles hardwareProfiles;

    @Value("${provisioning.token-ttl-seconds}")
    private int tokenttl;

    public DeviceProvisioningService(DeviceRepository deviceRepository,
                                     ProvisioningTokenRepository tokenRepository,
                                     Groups groups,
                                     FirmwareVersions firmwareVersions,
                                     KeycloakDeviceClientService keycloakDeviceClientService,
                                     HardwareProfiles hardwareProfiles) {
        this.deviceRepository = deviceRepository;
        this.tokenRepository = tokenRepository;
        this.firmwareVersions = firmwareVersions;
        this.groups = groups;
        this.keycloakDeviceClientService = keycloakDeviceClientService;
        this.hardwareProfiles = hardwareProfiles;
    }

    // Network names written into the install package (passwords are not kept)
    @Transactional
    public void rememberNetworks(String deviceId, String wifiSsid, String backupSsid) {
        deviceRepository.findByDeviceId(deviceId).ifPresent(device -> {
            device.setWifiSsid(wifiSsid);
            device.setBackupSsid(backupSsid);
        });
    }

    @Transactional
    public ProvisioningToken registerDevice(RegisterDeviceRequest request) {
        return registerDevice(request, tokenttl);
    }

    @Transactional
    public ProvisioningToken registerDevice(RegisterDeviceRequest request, int ttlSeconds) {
        String deviceName = request.deviceName();

        if (deviceName == null || deviceName.trim().isEmpty()) {
            throw new IllegalArgumentException("The field 'deviceName' is missing.");
        }

        if (!CurrentUser.isAdmin()) {
            if (request.groupId() == null || request.groupId().isBlank()) {
                throw new SecurityException("Usuários não-admin devem especificar um grupo ao provisionar.");
            }
            if (!groups.canManage(CurrentUser.id(), request.groupId())) {
                throw new SecurityException("Sem permissão de MEMBER/OWNER no grupo " + request.groupId() + ".");
            }
        }

        Device newDevice = new Device();
        newDevice.setName(deviceName);
        newDevice.setStatus(DeviceStatus.PENDING);
        newDevice.setChip(hardwareProfiles.forNew(request.chip()).getCode());
        newDevice.setIssuedByActorId(CurrentUser.id());
        newDevice.setIssuedByUsername(CurrentUser.username());

        deviceRepository.save(newDevice);

        if (request.groupId() != null && !request.groupId().isBlank()) {
            groups.addDevice(newDevice, request.groupId(), CurrentUser.id(), CurrentUser.username());
        }

        ProvisioningToken provisioningToken = new ProvisioningToken(newDevice, ttlSeconds);
        tokenRepository.save(provisioningToken);
        try (var context = LogContext.of(newDevice.getDeviceId())) {
            log.info("Provisionamento: device '{}' ({}) criado, espera a ativação por {} min",
                deviceName, newDevice.getChip(), ttlSeconds / 60);
        }
        return provisioningToken;
    }

    // Compensação do generatePackage: se a geração do pacote falhar depois do
    // registro, remove device+token na hora em vez de esperar o token expirar (24h).
    // Groups where the caller can provision (MEMBER/OWNER); null means admin, no restriction
    private Set<String> provisionableGroupIds() {
        if (CurrentUser.isAdmin()) return null;
        return new HashSet<>(groups.managedBy(CurrentUser.id()));
    }

    // Devices waiting for activation, limited to the caller's MEMBER/OWNER groups
    @Transactional(readOnly = true)
    public List<PendingDeviceDTO> listPending() {
        Set<String> allowed = provisionableGroupIds();
        return deviceRepository.findByStatusIn(List.of(DeviceStatus.PENDING, DeviceStatus.PROVISIONING)).stream()
                .map(d -> {
                    List<DeviceGroup> deviceGroups = groups.ofDevice(d.getId());
                    if (allowed != null && deviceGroups.stream().noneMatch(g -> allowed.contains(g.getGroupId()))) return null;
                    ProvisioningToken token = d.getProvisioningToken();
                    return new PendingDeviceDTO(
                            d.getDeviceId(), d.getName(), d.getChip(), d.getStatus(), d.getCreatedAt(),
                            d.getIssuedByUsername(),
                            deviceGroups.stream().map(DeviceGroup::getName).toList(),
                            token != null ? token.getExp() : null);
                })
                .filter(Objects::nonNull)
                .sorted(Comparator.comparing(PendingDeviceDTO::createdAt, Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
    }

    // Manual discard from the SPA: only devices that never activated
    @Transactional
    @Auditable(action = AuditAction.DEVICE_DELETED, targetType = "DEVICE", targetIdArg = 0)
    public void discardPending(String deviceId) {
        Device device = deviceRepository.findByDeviceId(deviceId)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.DEVICE_NOT_FOUND, "Device " + deviceId + " não encontrado."));
        Set<String> allowed = provisionableGroupIds();
        List<DeviceGroup> deviceGroups = groups.ofDevice(device.getId());
        // A device outside every group of the caller does not exist for them
        if (allowed != null && deviceGroups.stream().noneMatch(g -> groups.of(CurrentUser.id()).contains(g.getGroupId()))) {
            throw new ResourceNotFoundException(ErrorCode.DEVICE_NOT_FOUND, "Device " + deviceId + " não encontrado.");
        }
        if (allowed != null && deviceGroups.stream()
                .noneMatch(g -> allowed.contains(g.getGroupId()))) {
            throw new SecurityException("Sem permissão de MEMBER/OWNER no grupo do device.");
        }
        if (device.getStatus() != DeviceStatus.PENDING) {
            throw new ConflictException(ErrorCode.INVALID_STATE_TRANSITION,
                "Só é possível descartar device PENDING (atual: " + device.getStatus() + ").");
        }
        discardPendingDevice(deviceId);
    }

    @Transactional
    public void discardPendingDevice(String deviceId) {
        deviceRepository.findByDeviceId(deviceId).ifPresent(device -> {
            if (device.getStatus() != DeviceStatus.PENDING) return;
            groups.removeDevice(device.getId());
            deviceRepository.delete(device);
            try (var context = LogContext.of(deviceId)) {
                log.info("Provisionamento: device que nunca ativou foi descartado");
            }
        });
    }

    @Transactional
    public DeviceCredentialsDTO processDeviceRegistration(DeviceRegistrationRequest request) {
        // Se o token não foi emitido
        ProvisioningToken token = tokenRepository.findByToken(request.getProvisioningToken())
            .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.PROVISIONING_TOKEN_INVALID,
                "Token de provisionamento inválido."));
        
        token.validate(); 

        // Se o status não é Pendente
        Device device = token.getDevice();
        if (device.getStatus() != DeviceStatus.PENDING) {
            throw new SecurityException("Device not in PENDING status.");
        }

        // Valida que o device_id do request é o do device dono do token
        if (!device.getDeviceId().equals(request.getDeviceId())) {
            throw new SecurityException("Device ID does not match the provisioning token");
        }

        // Queima o token
        token.setUsed(true);

        FirmwareVersion provisioningFirmware = firmwareVersions
                .latestProvisioning(device.getChip())
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.FIRMWARE_NOT_FOUND,
                    "No provisioning firmware registered for " + device.getChip()));

        // MAC ja usado por outro device -> 409 em vez de 500 do unique constraint.
        deviceRepository.findByMacAddress(request.getMacAddress())
            .filter(existing -> !existing.getDeviceId().equals(device.getDeviceId()))
            .ifPresent(existing -> {
                // Public route: the operator finds the other device by MAC in the platform, the caller learns nothing more
                log.warn("Provisionamento: MAC {} já é do device {} ({})",
                    request.getMacAddress(), existing.getDeviceId(), existing.getStatus());
                throw new ConflictException(ErrorCode.DEVICE_ALREADY_PROVISIONED,
                    "MAC " + request.getMacAddress() + " ja registrado em outro device. "
                    + "Revogue o device anterior antes de reprovisionar o mesmo hardware.");
            });

        CreatedKeycloakClient created = keycloakDeviceClientService.createClient(device.getDeviceId());
        device.setDeviceId(request.getDeviceId());
        device.setMacAddress(request.getMacAddress());
        if (request.getHardwareModel() != null && !request.getHardwareModel().isBlank()) {
            device.setHardwareModel(request.getHardwareModel().trim());
        }
        device.setKeycloakInternalId(created.internalId());
        device.setStatus(DeviceStatus.PROVISIONING);
        device.setLastSeen(Instant.now());
        device.setFirmwareVersion(provisioningFirmware);

        // Propaga o autor do token para o device: quem gerou o zip que originou esse provisioning
        device.setIssuedByActorId(token.getCreatedByActorId());
        device.setIssuedByUsername(token.getCreatedByUsername());  

        log.info("Provisionamento: ativação aceita (MAC {}, firmware v{}), espera o primeiro status do device",
            request.getMacAddress(), provisioningFirmware.getVersion());

        // Retorna o PEM do certificado para o ESP32 guardar na memória (NVS)
        return new DeviceCredentialsDTO(created.clientId(), created.clientSecret());
    }

}
