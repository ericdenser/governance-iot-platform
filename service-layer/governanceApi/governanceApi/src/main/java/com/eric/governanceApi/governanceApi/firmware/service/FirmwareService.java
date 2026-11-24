package com.eric.governanceApi.governanceApi.firmware.service;

import com.eric.governanceApi.governanceApi.firmware.storage.FirmwareStorageService;
import com.eric.governanceApi.governanceApi.sensor.service.SensorService;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import com.eric.governanceApi.governanceApi.audit.Auditable;
import com.eric.governanceApi.governanceApi.command.client.AgentClient;
import com.eric.governanceApi.governanceApi.audit.domain.AuditAction;
import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.device.domain.TargetChip;
import com.eric.governanceApi.governanceApi.shared.exception.ErrorCode;
import com.eric.governanceApi.governanceApi.group.domain.GroupRole;
import com.eric.governanceApi.governanceApi.command.domain.CommandStatus;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareStatus;
import com.eric.governanceApi.governanceApi.shared.exception.ConflictException;
import com.eric.governanceApi.governanceApi.shared.exception.InfrastructureException;
import com.eric.governanceApi.governanceApi.shared.exception.ResourceNotFoundException;
import com.eric.governanceApi.governanceApi.command.domain.CommandBatch;
import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.firmware.domain.Firmware;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareSensorConfig;
import com.eric.governanceApi.governanceApi.sensor.domain.Sensor;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;
import com.eric.governanceApi.governanceApi.firmware.domain.DeployableVersionProjection;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareListProjection;
import com.eric.governanceApi.governanceApi.firmware.dto.CreateFirmwareRequestDTO;
import com.eric.governanceApi.governanceApi.firmware.dto.SensorConfigDTO;
import com.eric.governanceApi.governanceApi.firmware.dto.UploadVersionRequestDTO;
import com.eric.governanceApi.governanceApi.command.dto.AgentBroadcastResultDTO;
import com.eric.governanceApi.governanceApi.command.dto.CommandResultResponseDTO;
import com.eric.governanceApi.governanceApi.firmware.dto.FirmwareResponseDTO;
import com.eric.governanceApi.governanceApi.firmware.dto.FirmwareVersionResponseDTO;
import com.eric.governanceApi.governanceApi.firmware.dto.FirmwareVersionSummaryDTO;
import com.eric.governanceApi.governanceApi.command.repository.CommandBatchRepository;
import com.eric.governanceApi.governanceApi.command.repository.CommandRecordRepository;
import com.eric.governanceApi.governanceApi.device.repository.DeviceRepository;
import com.eric.governanceApi.governanceApi.firmware.repository.FirmwareRepository;
import com.eric.governanceApi.governanceApi.firmware.repository.FirmwareVersionRepository;
import com.eric.governanceApi.governanceApi.sensor.repository.SensorRepository;
import com.eric.governanceApi.governanceApi.group.repository.UserGroupAssignmentRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;
import software.amazon.awssdk.core.exception.SdkException;

@Slf4j
@Service
public class FirmwareService {

    private final FirmwareRepository firmwareRepository;
    private final FirmwareVersionRepository firmwareVersionRepository;
    private final DeviceRepository deviceRepository;
    private final AgentClient agentClient;
    private final SensorRepository sensorRepository;
    private final UserGroupAssignmentRepository assignmentRepository;
    private final FirmwareStorageService storageService;
    private final CommandBatchRepository commandBatchRepository;
    private final CommandRecordRepository commandRecordRepository;
    private final SensorService sensorService;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Value("${ota.max-firmware-size-mb:8}")
    private int maxSizeMb;

    // TTL da presigned URL: base + tempo do rollout em waves do agent.
    // ota.wave-size / ota.wave-interval-ms devem espelhar broadcast do agent-mqtt.
    @Value("${ota.presign-base-ttl-min:10}")
    private int presignBaseTtlMin;

    @Value("${ota.wave-size:50}")
    private int waveSize;

    @Value("${ota.wave-interval-ms:10000}")
    private long waveIntervalMs;

    public FirmwareService(FirmwareRepository firmwareRepository,
                           FirmwareVersionRepository firmwareVersionRepository,
                           DeviceRepository deviceRepository,
                           AgentClient agentClient,
                           SensorRepository sensorRepository,
                           UserGroupAssignmentRepository assignmentRepository, FirmwareStorageService storageService,
                           CommandBatchRepository commandBatchRepository,
                           CommandRecordRepository commandRecordRepository,
                           SensorService sensorService) {
        this.commandRecordRepository = commandRecordRepository;
        this.sensorService = sensorService;
        this.firmwareRepository = firmwareRepository;
        this.firmwareVersionRepository = firmwareVersionRepository;
        this.deviceRepository = deviceRepository;
        this.agentClient = agentClient;
        this.sensorRepository = sensorRepository;
        this.assignmentRepository = assignmentRepository;
        this.storageService = storageService;
        this.commandBatchRepository = commandBatchRepository;
    }


    // ─── Write ─────────────────────────────────────────────────────────────────

    @Auditable(action = AuditAction.FIRMWARE_UPLOADED, targetType = "FIRMWARE")
    @Transactional
    public FirmwareResponseDTO createFirmware(MultipartFile file, CreateFirmwareRequestDTO requestDTO) throws Exception {

        String ownerGroupId = resolveOwnerGroupIdForCreate(requestDTO);

        if (firmwareRepository.existsByNameInScope(requestDTO.firmwareName(), ownerGroupId)) {
            throw new ConflictException(ErrorCode.FIRMWARE_NAME_DUPLICATE,
                "Já existe um firmware chamado '" + requestDTO.firmwareName() + "' neste escopo.");
        }

        validateBinary(file, TargetChip.orDefault(requestDTO.targetChip()));
        String sha256 = computeSha256(file);
        String filename = persistBinary(file, requestDTO.initialVersion(), sha256);

        Firmware fw = new Firmware();
        fw.setFirmwareName(requestDTO.firmwareName());
        fw.setDescription(requestDTO.description());
        fw.setOwnerGroupId(ownerGroupId);
        fw.setProvisioningFirmware(requestDTO.isProvisioning());
        fw.setTargetChip(TargetChip.orDefault(requestDTO.targetChip()));

       
        FirmwareVersion v = buildVersion(fw, requestDTO.initialVersion(),
                                         file.getOriginalFilename(), filename, sha256,
                                         file.getSize(), null,
                                         FirmwareManifestReader.read(file.getBytes()),
                                         requestDTO.sensors(),
                                         requestDTO.deepSleepEnabled(),
                                         requestDTO.deepSleepIntervalS());
        fw.getVersions().add(v);

        firmwareRepository.save(fw);  // cascade grava a versão junto

        log.info("Firmware '{}' criado — ownerGroupId: {} | primeira versão v{} | ID: {}",
                 requestDTO.firmwareName(), ownerGroupId, requestDTO.initialVersion(), fw.getFirmwareId());

        return FirmwareResponseDTO.from(fw, v);
    }

    @Auditable(action = AuditAction.FIRMWARE_UPLOADED, targetType = "FIRMWARE", targetIdArg = 0)
    @Transactional
    public FirmwareVersionResponseDTO uploadNewVersion(String firmwareId, MultipartFile file, UploadVersionRequestDTO requestDTO) throws Exception {

        Firmware fw = firmwareRepository.findByFirmwareId(firmwareId)
            .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.FIRMWARE_NOT_FOUND,
                "Firmware " + firmwareId + " não encontrado."));

        requireFirmwareManagement(fw);

        // Firmware de provisioning: só ADMIN pode subir novas versões
        if (fw.isProvisioningFirmware() && !isAdmin()) {
            throw new SecurityException("Apenas administradores podem subir versões do firmware de provisionamento.");
        }

        if (firmwareVersionRepository.existsByFirmware_IdAndVersion(fw.getId(), requestDTO.version())) {
            throw new ConflictException(ErrorCode.FIRMWARE_VERSION_DUPLICATE,
                "Firmware '" + fw.getFirmwareName() + "' já possui versão v" + requestDTO.version() + ".");
        }

        validateBinary(file, fw.getTargetChip());
        String sha256 = computeSha256(file);
        String filename = persistBinary(file, requestDTO.version(), sha256);

        FirmwareVersion v = buildVersion(fw, requestDTO.version(),
                                         file.getOriginalFilename(), filename, sha256,
                                         file.getSize(), requestDTO.releaseNotes(),
                                         FirmwareManifestReader.read(file.getBytes()),
                                         requestDTO.sensors(),
                                         requestDTO.deepSleepEnabled(),
                                         requestDTO.deepSleepIntervalS());
        fw.getVersions().add(v);
        firmwareVersionRepository.save(v);

        log.info("Nova versão de '{}' registrada — v{} | ID: {}",
                 fw.getFirmwareName(), requestDTO.version(), v.getFirmwareVersionId());

        return FirmwareVersionResponseDTO.from(v);
    }

    @Auditable(action = AuditAction.FIRMWARE_DEPRECATED, targetType = "FIRMWARE", targetIdArg = 0)
    @Transactional
    public FirmwareVersionResponseDTO deprecateVersion(String versionId) {
        FirmwareVersion v = firmwareVersionRepository.findByFirmwareVersionId(versionId)
            .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.FIRMWARE_VERSION_NOT_FOUND,
                "Versão " + versionId + " não encontrada."));

        requireFirmwareManagement(v.getFirmware());

        if (v.getStatus() == FirmwareStatus.DEPRECATED) {
            return FirmwareVersionResponseDTO.from(v);
        }

        v.setStatus(FirmwareStatus.DEPRECATED);
        firmwareVersionRepository.save(v);

        log.info("Versão v{} de '{}' marcada como DEPRECATED",
                 v.getVersion(), v.getFirmware().getFirmwareName());

        return FirmwareVersionResponseDTO.from(v);
    }

    @Auditable(action = AuditAction.FIRMWARE_REACTIVATED, targetType = "FIRMWARE", targetIdArg = 0)
    @Transactional
    public FirmwareVersionResponseDTO reactivateVersion(String versionId) {
        FirmwareVersion v = firmwareVersionRepository.findByFirmwareVersionId(versionId)
            .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.FIRMWARE_VERSION_NOT_FOUND,
                "Versão " + versionId + " não encontrada."));

        requireFirmwareManagement(v.getFirmware());

        if (v.getStatus() != FirmwareStatus.DEPRECATED) {
            return FirmwareVersionResponseDTO.from(v);
        }

        v.setStatus(v.getDeployCount() > 0 ? FirmwareStatus.DEPLOYED : FirmwareStatus.STAGED);
        v.setReactivated(true);
        firmwareVersionRepository.save(v);

        log.info("Versão v{} de '{}' reativada ({})",
                 v.getVersion(), v.getFirmware().getFirmwareName(), v.getStatus());

        return FirmwareVersionResponseDTO.from(v);
    }

    @Auditable(action = AuditAction.FIRMWARE_DEPLOYED, targetType = "FIRMWARE", targetIdArg = 0)
    @Transactional
    public CommandResultResponseDTO deploy(String versionId, List<String> targetDevices) throws Exception {

        FirmwareVersion v = firmwareVersionRepository.findByFirmwareVersionId(versionId)
            .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.FIRMWARE_VERSION_NOT_FOUND,
                "Versão " + versionId + " não encontrada."));
                
        requireFirmwareAccess(v.getFirmware());
            
        if (v.getStatus() == FirmwareStatus.DEPRECATED) {
            throw new IllegalArgumentException(
                "Versão v" + v.getVersion() + " está DEPRECATED e não pode ser deployada.");
        }

        if (v.getStatus() == FirmwareStatus.CORRUPTED) {
            throw new ConflictException(ErrorCode.FIRMWARE_VERSION_CORRUPTED,
                "Versão v" + v.getVersion() + " está CORRUPTED (binário ausente no storage). Reenvie o binário antes de deployar.");
        }

        // Presigned url for object storage — TTL cobre a última wave do rollout
        String signedUrl = storageService.presignDownloadUrl(v.getFilename(), presignTtlFor(targetDevices.size()));

        Map<String, Object> payload = Map.of(
            "version", v.getVersion(),
            "url",     signedUrl,
            "versionSHA", v.getSha256(),
            "force", v.isReactivated()
        );

        List<String> activeDevs = new ArrayList<>();
        List<String> skipped    = new ArrayList<>();
        List<String> notFound   = new ArrayList<>();
        Map<String, CommandRecord> pendingByDeviceId = new HashMap<>();

        String payloadJson = MAPPER.writeValueAsString(payload);

        CommandBatch batch = new CommandBatch();
        batch.setCommandType(DeviceCommands.UPDATE);
        batch.setTargetVersionId(v.getFirmwareVersionId());
        batch.setTargetVersionLabel(v.getVersion());
        batch.setPayload(payloadJson);
        commandBatchRepository.save(batch);

        TargetChip fwChip = v.getFirmware().getTargetChip();

        for (String devId : targetDevices) {
            deviceRepository.findByDeviceId(devId).ifPresentOrElse(
                device -> {
                    if (device.getChip() != fwChip) {
                        skipped.add(devId);
                        addSkippedRecord(device, batch, payloadJson, v.getFirmwareVersionId(),
                            "Firmware para " + fwChip + ", device é " + device.getChip() + ".");
                        log.warn("Device {} ignorado. Chip {} incompatível com firmware {}", devId, device.getChip(), fwChip);
                        return;
                    }
                    if (device.getStatus() == DeviceStatus.COMMAND_PENDING) {
                        skipped.add(devId);
                        addSkippedRecord(device, batch, payloadJson, v.getFirmwareVersionId(),
                            "Já existe um comando pendente em execução.");
                        log.warn("Device {} ignorado. Já existe um comando pendente em execução.", devId);
                        return;
                    }
                    if (device.getStatus() != DeviceStatus.ACTIVE) {
                        skipped.add(devId);
                        addSkippedRecord(device, batch, payloadJson, v.getFirmwareVersionId(),
                            "Device não está ACTIVE (status=" + device.getStatus() + ").");
                        log.info("Device de ID {} não está ACTIVE, skippando...", devId);
                        return;
                    }
                    FirmwareVersion currentVer = device.getFirmwareVersion();
                    if (currentVer != null && currentVer.getFirmwareVersionId().equals(v.getFirmwareVersionId())) {
                        skipped.add(devId);
                        addSkippedRecord(device, batch, payloadJson, v.getFirmwareVersionId(),
                            "Já está na versão v" + v.getVersion() + ".");
                        log.warn("Device {} ignorado. Já está na versão v{}", devId, v.getVersion());
                        return;
                    }
                    CommandRecord record = new CommandRecord();
                    record.setCommandType(DeviceCommands.UPDATE);
                    record.setPayload(payloadJson);
                    record.setTargetVersionId(v.getFirmwareVersionId());
                    record.setBatch(batch);
                    device.addCommandRecord(record);
                    // persisted on its own: a cascade from the device would leave this instance untracked
                    CommandRecord tracked = commandRecordRepository.save(record);
                    device.setAttemptedFirmwareVersion(v);  // marca OTA em andamento
                    device.setStatus(DeviceStatus.COMMAND_PENDING);
                    activeDevs.add(devId);
                    pendingByDeviceId.put(devId, tracked);
                    log.info("Device de ID {} válido, status alterado para COMMAND_PENDING", devId);
                    deviceRepository.save(device);
                }, () -> {
                    skipped.add(devId);
                    notFound.add(devId);
                    log.info("Device de ID {} não encontrado, skippando...", devId);
                });
        }

        if (!notFound.isEmpty()) {
            batch.setNotFoundIds(String.join(",", notFound));
            commandBatchRepository.save(batch);
        }

        if (activeDevs.isEmpty()) {
            return new CommandResultResponseDTO(
                DeviceCommands.UPDATE.toString(),
                List.of(),
                List.of(),
                skipped
            );
        }

        AgentBroadcastResultDTO agentResult = agentClient.broadcastCommands(DeviceCommands.UPDATE, payload, activeDevs);

        // Devices que o agent não conseguiu publicar: fecha o record e libera o device
        for (String devId : agentResult.failed()) {
            CommandRecord record = pendingByDeviceId.get(devId);
            if (record == null) continue;
            record.setStatus(CommandStatus.PUBLISH_FAILED);
            record.setCompletedAt(Instant.now());
            record.setErrorMessage("Falha ao publicar no broker MQTT (agent).");
            deviceRepository.findByDeviceId(devId).ifPresent(device -> {
                device.setStatus(DeviceStatus.ACTIVE);
                device.setAttemptedFirmwareVersion(null);
                deviceRepository.save(device);
            });
            log.warn("Device {}: publish falhou no agent — record marcado PUBLISH_FAILED e device liberado.", devId);
        }

        return new CommandResultResponseDTO(
            DeviceCommands.UPDATE.toString(),
            agentResult.publishedTo(),
            agentResult.failed(),
            skipped);
    }

    private Duration presignTtlFor(int targetCount) {
        long waves = Math.ceilDiv(Math.max(targetCount, 1), waveSize);
        return Duration.ofMinutes(presignBaseTtlMin).plusMillis(waves * waveIntervalMs);
    }

    private void addSkippedRecord(Device device, CommandBatch batch, String payloadJson,
                                  String targetVersionId, String reason) {
        CommandRecord record = new CommandRecord();
        record.setCommandType(DeviceCommands.UPDATE);
        record.setPayload(payloadJson);
        record.setTargetVersionId(targetVersionId);
        record.setBatch(batch);
        record.setStatus(CommandStatus.SKIPPED);
        record.setCompletedAt(Instant.now());
        record.setErrorMessage(reason);
        device.addCommandRecord(record);
        deviceRepository.save(device);
    }

    /**
     * Restore binary of a CORRUPTED version. The file must have the exactly SHA-256 registered on CMDB — its the same binary, not a new version.
     */
    @Auditable(action = AuditAction.FIRMWARE_BINARY_REUPLOADED, targetType = "FIRMWARE", targetIdArg = 0)
    @Transactional
    public FirmwareVersionResponseDTO reuploadBinary(String versionId, MultipartFile file) throws Exception {
        FirmwareVersion v = firmwareVersionRepository.findByFirmwareVersionId(versionId)
            .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.FIRMWARE_VERSION_NOT_FOUND,
                "Versão " + versionId + " não encontrada."));

        requireFirmwareManagement(v.getFirmware());

        if (v.getStatus() != FirmwareStatus.CORRUPTED) {
            throw new IllegalArgumentException(
                "Reenvio de binário só é permitido para versões CORRUPTED (status atual: " + v.getStatus() + ").");
        }

        validateBinary(file, v.getFirmware().getTargetChip());
        String sha256 = computeSha256(file);
        if (!sha256.equals(v.getSha256())) {
            throw new IllegalArgumentException(
                "SHA-256 do arquivo não confere com o binário original da versão v" + v.getVersion()
                + ". Esperado: " + v.getSha256() + " — recebido: " + sha256 + ".");
        }

        try {
            storageService.store(v.getFilename(), file.getInputStream(), file.getSize());
        } catch (IOException | SdkException e) {
            throw new InfrastructureException(ErrorCode.STORAGE_UNAVAILABLE,
                "Error while sending the firmware to the storage: " + e.getMessage());
        }

        v.setStatus(v.getDeployCount() > 0 ? FirmwareStatus.DEPLOYED : FirmwareStatus.STAGED);
        firmwareVersionRepository.save(v);

        log.info("Binário da versão v{} de '{}' reenviado — status restaurado para {}.",
                 v.getVersion(), v.getFirmware().getFirmwareName(), v.getStatus());

        return FirmwareVersionResponseDTO.from(v);
    }

    // Hard delete of a version. Requires DEPRECATED and no device refering (current/previous/attempted). 
    @Auditable(action = AuditAction.FIRMWARE_VERSION_DELETED, targetType = "FIRMWARE", targetIdArg = 0)
    @Transactional
    public void deleteVersion(String versionId) {
        FirmwareVersion v = firmwareVersionRepository.findByFirmwareVersionId(versionId)
            .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.FIRMWARE_VERSION_NOT_FOUND,
                "Versão " + versionId + " não encontrada."));

        requireFirmwareOwnership(v.getFirmware());

        if (v.getStatus() != FirmwareStatus.DEPRECATED) {
            throw new ConflictException(ErrorCode.FIRMWARE_VERSION_MUST_BE_DEPRECATED,
                "Versão v" + v.getVersion() + " precisa estar DEPRECATED para ser deletada (status atual: "
                + v.getStatus() + ").");
        }

        long refs = deviceRepository.countDevicesReferencingVersion(v.getId());
        if (refs > 0) {
            throw new ConflictException(ErrorCode.FIRMWARE_VERSION_IN_USE,
                "Versão v" + v.getVersion() + " ainda é referenciada por " + refs + " device(s).");
        }

        deleteBinaryOrFail(v.getFilename());

        Firmware fw = v.getFirmware();
        fw.getVersions().remove(v);
        firmwareVersionRepository.delete(v);

        log.info("Versão v{} de '{}' deletada (binário '{}' removido do storage).",
                 v.getVersion(), fw.getFirmwareName(), v.getFilename());
    }

    /**
     * Hard delete of product + all versions. Require: not being provisioning,
     * all versions DEPRECATED and no device refering.
     */
    @Auditable(action = AuditAction.FIRMWARE_DELETED, targetType = "FIRMWARE", targetIdArg = 0)
    @Transactional
    public void deleteFirmware(String firmwareId) {
        Firmware fw = firmwareRepository.findByFirmwareId(firmwareId)
            .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.FIRMWARE_NOT_FOUND,
                "Firmware " + firmwareId + " não encontrado."));

        requireFirmwareOwnership(fw);

        // if (fw.isProvisioningFirmware()) {
        //     throw new ConflictException(ErrorCode.FIRMWARE_IS_PROVISIONING,
        //         "Firmware '" + fw.getFirmwareName() + "' é o firmware de provisionamento e não pode ser deletado.");
        // }

        long activeVersions = fw.getVersions().stream()
            .filter(v -> v.getStatus() != FirmwareStatus.DEPRECATED)
            .count();
        if (activeVersions > 0) {
            throw new ConflictException(ErrorCode.FIRMWARE_HAS_ACTIVE_VERSIONS,
                "Firmware '" + fw.getFirmwareName() + "' possui " + activeVersions
                + " versão(ões) não-DEPRECATED. Deprecie todas antes de deletar.");
        }

        for (FirmwareVersion v : fw.getVersions()) {
            long refs = deviceRepository.countDevicesReferencingVersion(v.getId());
            if (refs > 0) {
                throw new ConflictException(ErrorCode.FIRMWARE_VERSION_IN_USE,
                    "Versão v" + v.getVersion() + " ainda é referenciada por " + refs + " device(s).");
            }
        }

        for (FirmwareVersion v : fw.getVersions()) {
            deleteBinaryOrFail(v.getFilename());
        }

        firmwareRepository.delete(fw);

        log.info("Firmware '{}' deletado com {} versão(ões) e binários removidos do storage.",
                 fw.getFirmwareName(), fw.getVersions().size());
    }

    private void deleteBinaryOrFail(String filename) {
        try {
            storageService.delete(filename);
        } catch (SdkException e) {
            throw new InfrastructureException(ErrorCode.STORAGE_UNAVAILABLE,
                "Falha ao remover binário '" + filename + "' do storage: " + e.getMessage());
        }
    }

    @Auditable(action = AuditAction.FIRMWARE_SET_PROVISIONING, targetType = "FIRMWARE", targetIdArg = 0)
    @Transactional
    public FirmwareResponseDTO setProvisioningFirmware(String firmwareId) {
        if (!isAdmin()) {
            throw new SecurityException("Apenas administradores podem definir o firmware de provisionamento.");
        }

        Firmware fw = firmwareRepository.findByFirmwareId(firmwareId)
            .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.FIRMWARE_NOT_FOUND,
                "Firmware " + firmwareId + " não encontrado."));

        if (fw.getOwnerGroupId() != null) {
            throw new IllegalArgumentException(
                "Apenas firmwares de plataforma podem ser marcados como provisionamento.");
        }

        FirmwareVersion latest = firmwareVersionRepository
            .findFirstByFirmware_FirmwareIdOrderByUploadedAtDesc(firmwareId)
            .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.FIRMWARE_VERSION_NOT_FOUND,
                "Firmware " + firmwareId + " não tem versão registrada para ser provisionamento."));

        if (latest.getStatus() == FirmwareStatus.DEPRECATED) {
            throw new IllegalArgumentException(
                "Versão mais recente (v" + latest.getVersion() + ") está DEPRECATED — não pode ser provisionamento.");
        }

        if (latest.getStatus() == FirmwareStatus.CORRUPTED) {
            throw new ConflictException(ErrorCode.FIRMWARE_VERSION_CORRUPTED,
                "Versão mais recente (v" + latest.getVersion() + ") está CORRUPTED — reenvie o binário antes.");
        }

        firmwareRepository.findByProvisioningFirmwareTrueAndTargetChip(fw.getTargetChip()).ifPresent(current -> {
            if (!current.getFirmwareId().equals(fw.getFirmwareId())) {
                current.setProvisioningFirmware(false);
                // flushed now: the unique index allows one provisioning firmware per hardware at any moment
                firmwareRepository.saveAndFlush(current);
            }
        });

        fw.setProvisioningFirmware(true);
        firmwareRepository.save(fw);

        log.info("Firmware '{}' definido como provisionamento (versão em uso: v{}).",
                 fw.getFirmwareName(), latest.getVersion());

        return FirmwareResponseDTO.from(fw, latest);
    }


    // ─── Read ──────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public FirmwareResponseDTO getByFirmwareId(String firmwareId) {
        Firmware fw = firmwareRepository.findByFirmwareId(firmwareId)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.FIRMWARE_NOT_FOUND,
                "Firmware " + firmwareId + " não encontrado."));

        requireFirmwareAccess(fw);

        FirmwareVersion latest = firmwareVersionRepository
            .findFirstByFirmware_FirmwareIdOrderByUploadedAtDesc(firmwareId)
            .orElse(null);

        return FirmwareResponseDTO.from(fw, latest);
    }

    @Transactional(readOnly = true)
    public FirmwareVersionResponseDTO getByVersionId(String versionId) {
        FirmwareVersion v = firmwareVersionRepository.findByFirmwareVersionId(versionId)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.FIRMWARE_VERSION_NOT_FOUND,
                "Versão " + versionId + " não encontrada."));

        requireFirmwareAccess(v.getFirmware());
        return FirmwareVersionResponseDTO.from(v);
    }

    // Usado pelo FlashPackageService: versão mais recente do product de provisioning. 
    @Transactional(readOnly = true)
    public FirmwareVersion getProvisioningVersion(TargetChip chip) {
        return firmwareVersionRepository.findFirstByFirmware_ProvisioningFirmwareTrueAndFirmware_TargetChipOrderByUploadedAtDesc(chip)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.FIRMWARE_NOT_FOUND,
                    "Nenhum firmware de provisioning disponível."));
    }

    @Transactional(readOnly = true)
    public List<FirmwareResponseDTO> listFirmware() {
        List<FirmwareListProjection> rows = isAdmin()
            ? firmwareRepository.findAllRowsAdmin()
            : firmwareRepository.findVisibleRowsByGroup(currentUserGroupIds());

        return rows.stream()
            .map(row -> new FirmwareResponseDTO(
                row.firmwareId(),
                row.firmwareName(),
                row.description(),
                row.ownerGroupId(),
                row.provisioningFirmware(),
                row.targetChip(),
                row.createdAt(),
                row.createdByActorId(),
                row.createdByUsername(),
                row.versionsCount().intValue(),
                row.latestVersionId() == null ? null : new FirmwareVersionSummaryDTO(
                    row.latestVersionId(),
                    row.latestVersionString(),
                    row.latestStatus(),
                    row.latestUploadedAt(),
                    row.latestCreatedByUsername(),
                    row.latestDeployCount() != null ? row.latestDeployCount() : 0,
                    row.latestSizeBytes() != null ? row.latestSizeBytes() : 0L,
                    Boolean.TRUE.equals(row.latestDeepSleepEnabled()),
                    row.latestDeepSleepIntervalS(),
                    null
                )
            ))
            .toList();
    }

    @Transactional(readOnly = true)
    public List<FirmwareVersionSummaryDTO> listVersions(String firmwareId) {
        Firmware fw = firmwareRepository.findByFirmwareId(firmwareId)
            .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.FIRMWARE_NOT_FOUND,
                "Firmware " + firmwareId + " não encontrado."));

        requireFirmwareAccess(fw);

        return firmwareVersionRepository
            .findByFirmware_FirmwareIdOrderByUploadedAtDesc(firmwareId)
            .stream()
            .map(FirmwareVersionSummaryDTO::from)
            .toList();
    }

    @Transactional(readOnly = true)
    public List<DeployableVersionProjection> listDeployable() {
        return isAdmin()
            ? firmwareVersionRepository.findAllDeployableAdmin()
            : firmwareVersionRepository.findDeployableByGroups(currentUserGroupIds());
    }


    // ─── Auth helpers ──────────────────────────────────────────────────────────

    private boolean isAdmin() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> a.getAuthority().equals("ROLE_ADMIN"));
    }

    private String currentActorId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof Jwt jwt) {
            return jwt.getSubject();
        }
        return null;
    }

    private List<String> currentUserGroupIds() {
        String uid = currentActorId();
        if (uid == null) return List.of();
        return assignmentRepository.findGroupUuidsByKeycloakUserId(uid);
    }

    private List<String> currentUserManagementGroupIds() {
        String uid = currentActorId();
        if (uid == null) return List.of();
        return assignmentRepository.findGroupUuidsByKeycloakUserIdAndRoles(
            uid, List.of(GroupRole.MEMBER, GroupRole.OWNER));
    }

    private void requireFirmwareAccess(Firmware fw) {
        if (isAdmin()) return;
        if (fw.getOwnerGroupId() == null) return; // firmware de plataforma é visível a todos
        List<String> groupIds = currentUserGroupIds();
        if (!groupIds.contains(fw.getOwnerGroupId())) {
            throw new ResourceNotFoundException(ErrorCode.FIRMWARE_NOT_FOUND,
                "Firmware " + fw.getFirmwareId() + " não encontrado.");
        }
    }

    // Delete é destrutivo: só OWNER do grupo dono (ou admin). MEMBER não basta.
    private void requireFirmwareOwnership(Firmware fw) {
        if (isAdmin()) return;
        if (fw.getOwnerGroupId() == null) {
            throw new SecurityException("Apenas administradores podem deletar firmware de plataforma.");
        }
        String uid = currentActorId();
        List<String> ownerGroupIds = uid == null ? List.of()
            : assignmentRepository.findGroupUuidsByKeycloakUserIdAndRoles(uid, List.of(GroupRole.OWNER));
        if (!ownerGroupIds.contains(fw.getOwnerGroupId())) {
            throw new SecurityException("Você precisa ser OWNER do grupo dono deste firmware para deletá-lo.");
        }
    }

    private void requireFirmwareManagement(Firmware fw) {
        if (isAdmin()) return;
        if (fw.getOwnerGroupId() == null) {
            throw new SecurityException("Apenas administradores podem gerenciar firmware de plataforma.");
        }
        List<String> managementGroupIds = currentUserManagementGroupIds();
        if (!managementGroupIds.contains(fw.getOwnerGroupId())) {
            throw new SecurityException("Você precisa ser MEMBER ou OWNER do grupo dono deste firmware.");
        }
    }

    private String resolveOwnerGroupIdForCreate(CreateFirmwareRequestDTO requestDTO) {
        if (requestDTO.isProvisioning()) {
            if (!isAdmin()) {
                throw new SecurityException("Apenas administradores podem criar firmware de provisionamento.");
            }
            TargetChip chip = TargetChip.orDefault(requestDTO.targetChip());
            if (firmwareRepository.findByProvisioningFirmwareTrueAndTargetChip(chip).isPresent()) {
                throw new ConflictException(ErrorCode.CONFLICT,
                    "Já existe firmware de provisionamento registrado para " + chip + ".");
            }
            return null;
        }
        if (isAdmin()) {
            return requestDTO.ownerGroupId();
        }
        String ownerGroupId = requestDTO.ownerGroupId();
        if (ownerGroupId == null || ownerGroupId.isBlank()) {
            throw new IllegalArgumentException("Informe o grupo ao qual o firmware pertence.");
        }
        String actorId = currentActorId();
        List<String> managementGroupIds = assignmentRepository.findGroupUuidsByKeycloakUserIdAndRoles(
            actorId, List.of(GroupRole.MEMBER, GroupRole.OWNER));
        if (!managementGroupIds.contains(ownerGroupId)) {
            throw new SecurityException("Você não é MEMBER ou OWNER do grupo informado.");
        }
        return ownerGroupId;
    }


    // ─── Binary handling ───────────────────────────────────────────────────────

    private String persistBinary(MultipartFile file, String version, String sha256) {
        String filename = "firmware_v" + version + "_" + sha256.substring(0, 12) + ".bin";
        
        try {
            storageService.store(filename, file.getInputStream(), file.getSize());
        } catch (IOException | SdkException e) {
            throw new InfrastructureException(ErrorCode.STORAGE_UNAVAILABLE,
                "Error while sending the firmware to the storage: " + e.getMessage());
        }
        
        return filename;
    }

    private FirmwareVersion buildVersion(Firmware fw, String version, String originalFilename,
                                         String filename, String sha256, long sizeBytes,
                                         String releaseNotes, List<FirmwareManifestReader.SensorInfo> manifest,
                                         List<SensorConfigDTO> sensors,
                                         boolean deepSleepEnabled, Integer deepSleepIntervalS) {
        if (deepSleepEnabled && (deepSleepIntervalS == null || deepSleepIntervalS < 30)) {
            throw new IllegalArgumentException(
                "Firmware com deep sleep habilitado precisa de deepSleepIntervalS >= 30.");
        }

        FirmwareVersion v = new FirmwareVersion();
        v.setFirmware(fw);
        v.setVersion(version);
        v.setFilename(filename);
        v.setOriginalFilename(originalFilename);
        v.setSha256(sha256);
        v.setSizeBytes(sizeBytes);
        v.setReleaseNotes(releaseNotes);
        v.setStatus(FirmwareStatus.STAGED);
        v.setDeepSleepEnabled(deepSleepEnabled);
        v.setDeepSleepIntervalS(deepSleepEnabled ? deepSleepIntervalS : null);
        attachSensors(v, manifest, sensors);
        return v;
    }

    // The manifest in the binary wins; the manual list is only for binaries without one
    private void attachSensors(FirmwareVersion v, List<FirmwareManifestReader.SensorInfo> manifest,
                               List<SensorConfigDTO> sensors) {
        if (!manifest.isEmpty()) {
            Map<String, Sensor> catalog = sensorService.ensureRegistered(
                manifest.stream().map(FirmwareManifestReader.SensorInfo::code).toList());
            for (FirmwareManifestReader.SensorInfo info : manifest) {
                Sensor sensor = catalog.get(info.code());
                if (sensor == null) continue;
                FirmwareSensorConfig cfg = new FirmwareSensorConfig();
                cfg.setFirmwareVersion(v);
                cfg.setSensor(sensor);
                cfg.setPinMap(info.pins());
                cfg.setMetrics(String.join(",", info.metrics()));
                v.getSensorConfigs().add(cfg);
            }
            log.info("Manifesto do binario: {} sensor(es) {}", manifest.size(),
                     manifest.stream().map(FirmwareManifestReader.SensorInfo::code).toList());
            return;
        }

        if (sensors == null || sensors.isEmpty()) return;
        for (SensorConfigDTO sensorDto : sensors) {
            sensorRepository.findBySensorId(sensorDto.sensorId()).ifPresent(sensor -> {
                FirmwareSensorConfig cfg = new FirmwareSensorConfig();
                cfg.setFirmwareVersion(v);
                cfg.setSensor(sensor);
                v.getSensorConfigs().add(cfg);
            });
        }
    }

    private void validateBinary(MultipartFile file, TargetChip chip) throws IOException {

        if (file.isEmpty()) {
            log.warn("Arquivo vazio.");
            throw new IllegalArgumentException("Arquivo vazio.");
        }

        if (chip.isLinux()) {
            validateLinuxFile(file);
            return;
        }

        String name = file.getOriginalFilename();

        if (name == null || !name.toLowerCase().endsWith(".bin")) {
            log.warn("Apenas .bin aceito. Recebido: {}", name);
            throw new IllegalArgumentException("Apenas .bin aceito. Recebido: " + name);
        }

        long maxBytes = (long) maxSizeMb * 1024 * 1024;
        if (file.getSize() > maxBytes) {
            log.warn("Excede {}MB. Recebido: {} bytes.", maxSizeMb, file.getSize());
            throw new IllegalArgumentException(String.format(
                "Excede %dMB. Recebido: %d bytes.", maxSizeMb, file.getSize()));
        }

        if (file.getSize() < 30_000) {
            log.warn("Muito pequeno ({} bytes). Mínimo: ~30KB.", file.getSize());
            throw new IllegalArgumentException(String.format(
                "Muito pequeno (%d bytes). Mínimo: ~30KB.", file.getSize()));
        }

        byte[] header = new byte[16];
        try (InputStream is = file.getInputStream()) {
            if (is.read(header) < 16) {
                log.warn("Arquivo curto demais.");
                throw new IllegalArgumentException("Arquivo curto demais.");
            }
        }
        if ((header[0] & 0xFF) != 0xE9) {
            log.warn("Magic byte 0x{} inválido. Esperado: 0xE9.", String.format("%02X", header[0] & 0xFF));
            throw new IllegalArgumentException(String.format(
                "Magic byte 0x%02X inválido. Esperado: 0xE9.", header[0] & 0xFF));
        }
    }

    // Linux firmware is one file: an ELF for the board architecture, a script or a Python zipapp
    private void validateLinuxFile(MultipartFile file) throws IOException {
        long maxBytes = (long) maxSizeMb * 1024 * 1024;
        if (file.getSize() > maxBytes) {
            throw new IllegalArgumentException(String.format(
                "Excede %dMB. Recebido: %d bytes.", maxSizeMb, file.getSize()));
        }

        byte[] header = new byte[20];
        int read;
        try (InputStream is = file.getInputStream()) {
            read = is.readNBytes(header, 0, header.length);
        }

        String problem = LinuxFirmwareFormat.check(header, read);
        if (problem != null) {
            log.warn("Arquivo Linux recusado: {}", problem);
            throw new IllegalArgumentException(problem);
        }
    }

    private String computeSha256(MultipartFile file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream is = file.getInputStream()) {
            byte[] buf = new byte[8192];
            int read;
            while ((read = is.read(buf)) != -1) digest.update(buf, 0, read);
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) hex.append(String.format("%02x", b));
        return hex.toString();
    }
}
