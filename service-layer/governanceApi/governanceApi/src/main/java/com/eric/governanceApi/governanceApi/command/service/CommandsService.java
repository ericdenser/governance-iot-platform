package com.eric.governanceApi.governanceApi.command.service;


import com.eric.governanceApi.governanceApi.shared.web.LogContext;
import com.eric.governanceApi.governanceApi.hardware.domain.HardwareProfile;
import com.eric.governanceApi.governanceApi.hardware.service.HardwareProfiles;
import com.eric.governanceApi.governanceApi.shared.security.CurrentUser;
import com.eric.governanceApi.governanceApi.audit.service.AuditService;
import com.eric.governanceApi.governanceApi.command.client.AgentClient;
import com.eric.governanceApi.governanceApi.audit.domain.AuditAction;
import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.shared.exception.ErrorCode;
import com.eric.governanceApi.governanceApi.command.domain.CommandStatus;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.shared.exception.ResourceNotFoundException;
import com.eric.governanceApi.governanceApi.command.domain.CommandBatch;
import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.command.dto.CommandRequest;
import com.eric.governanceApi.governanceApi.command.dto.AgentBroadcastResultDTO;
import com.eric.governanceApi.governanceApi.command.dto.CommandBatchResponseDTO;
import com.eric.governanceApi.governanceApi.command.dto.CommandRecordResponseDTO;
import com.eric.governanceApi.governanceApi.command.dto.CommandResultResponseDTO;
import com.eric.governanceApi.governanceApi.command.repository.CommandBatchRepository;
import com.eric.governanceApi.governanceApi.command.repository.CommandRecordRepository;
import com.eric.governanceApi.governanceApi.device.service.Devices;
import com.eric.governanceApi.governanceApi.group.service.Groups;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

@Service
@Slf4j
public class CommandsService {

    private static final ObjectMapper JSON = new ObjectMapper();


    private final Devices devices;
    private final AgentClient agentClient;
    private final UpdateDeployment updateDeployment;
    private final AuditService auditService;
    private final Groups groups;
    private final CommandBatchRepository commandBatchRepository;
    private final CommandRecordRepository commandRecordRepository;
    private final HardwareProfiles hardwareProfiles;

    public CommandsService(Devices devices, AgentClient agentClient,
                           UpdateDeployment updateDeployment, AuditService auditService,
                           Groups groups,
                           CommandBatchRepository commandBatchRepository,
                           CommandRecordRepository commandRecordRepository,
                           HardwareProfiles hardwareProfiles) {
        this.devices = devices;
        this.agentClient = agentClient;
        this.updateDeployment = updateDeployment;
        this.auditService = auditService;
        this.groups = groups;
        this.commandBatchRepository = commandBatchRepository;
        this.commandRecordRepository = commandRecordRepository;
        this.hardwareProfiles = hardwareProfiles;
    }

    // UPDATE vai para UpdateDeployment que tem seu próprio @Auditable(FIRMWARE_DEPLOYED)
    // Simples (REBOOT, DEEP_SLEEP, ROLLBACK) auditamos manualmente para evitar duplo registro
    @Transactional
    public CommandResultResponseDTO execute(CommandRequest request) throws Exception {
        CommandRequest authorized = filterAuthorizedDevices(request);
        return switch (authorized.command()) {
            case UPDATE           -> updateDeployment.deploy(
                                        authorized.params().get("versionId").toString(),
                                        authorized.targetDevices());
            case REBOOT, DEEP_SLEEP, FIRMWARE_ROLLBACK, WIFI_SET, WIFI_SWITCH, PLATFORM_SET -> handleSimpleCommand(authorized);
        };
    }

    private CommandRequest filterAuthorizedDevices(CommandRequest request) {
        if (CurrentUser.isAdmin()) return request;
        // a wrong address takes the device away from this platform
        if (request.command() == DeviceCommands.PLATFORM_SET) {
            throw new SecurityException("Só um administrador pode trocar o endereço da plataforma.");
        }
        String actorId = CurrentUser.id();
        if (actorId == null) throw new SecurityException("Não autenticado.");

        List<String> allowed = request.targetDevices().stream()
                .filter(devId -> groups.canCommand(actorId, devId))
                .toList();

        if (allowed.isEmpty()) {
            throw new SecurityException("Sem permissão de MEMBER/OWNER para enviar comandos a nenhum dos devices solicitados.");
        }
        if (allowed.size() == request.targetDevices().size()) return request;
        return new CommandRequest(request.command(), allowed, request.params());
    }

    private CommandResultResponseDTO handleSimpleCommand(CommandRequest request) {
        String actorId = CurrentUser.id();
        String actorUsername = CurrentUser.username();


        List<String> activeDevs = new ArrayList<>();
        List<String> skipped    = new ArrayList<>();
        List<String> notFound   = new ArrayList<>();
        Map<String, CommandRecord> pendingByDeviceId = new HashMap<>();

        // validated before anything is stored; only the masked form reaches the database
        Map<String, Object> payload = buildPayload(request.command(), request.params());
        String payloadStr = storedPayload(request.command(), request.params());

        CommandBatch batch = new CommandBatch();
        batch.setCommandType(request.command());
        batch.setPayload(payloadStr);
        commandBatchRepository.save(batch);

        for (String devId : request.targetDevices()) {
            devices.find(devId).ifPresentOrElse(device -> {
                HardwareProfile hardware = hardwareProfiles.require(device.getChip());
                if (!hardware.supports(request.command().name())) {
                    skipped.add(devId);
                    addSkippedRecord(device, batch, request,
                        hardware.getLabel() + " não aceita o comando " + request.command() + ".");
                    return;
                }
                if (device.getStatus() == DeviceStatus.COMMAND_PENDING) {
                    skipped.add(devId);
                    addSkippedRecord(device, batch, request, "Já existe um comando pendente em execução.");
                    return;
                }
                if (device.getStatus() != DeviceStatus.ACTIVE) {
                    skipped.add(devId);
                    addSkippedRecord(device, batch, request, "Device não está ACTIVE (status=" + device.getStatus() + ").");
                    return;
                }

                CommandRecord record = new CommandRecord();
                record.setCommandType(request.command());
                record.setPayload(payloadStr);
                record.setBatch(batch);
                device.addCommandRecord(record);
                // persisted on its own: a cascade from the device would leave this instance untracked
                record = commandRecordRepository.save(record);
                device.startCommand();
                activeDevs.add(devId);
                pendingByDeviceId.put(devId, record);
                devices.save(device);

            }, () -> {
                skipped.add(devId);
                notFound.add(devId);
                try (var context = LogContext.of(devId)) {
                    log.warn("Comando ignorado: device não encontrado");
                }
            });
        }

        if (!notFound.isEmpty()) {
            batch.setNotFoundIds(String.join(",", notFound));
            commandBatchRepository.save(batch);
        }

        CommandResultResponseDTO result;

        if (activeDevs.isEmpty()) {
            result = new CommandResultResponseDTO(request.command().name(), List.of(), List.of(), skipped);
        } else {
            AgentBroadcastResultDTO agentResult = agentClient.broadcastCommands(request.command(), payload, activeDevs);
            for (String devId : agentResult.failed()) {
                CommandRecord record = pendingByDeviceId.get(devId);
                if (record == null) continue;
                record.setStatus(CommandStatus.PUBLISH_FAILED);
                record.setCompletedAt(Instant.now());
                record.setErrorMessage("Falha ao publicar no broker MQTT (agent).");
                devices.find(devId).ifPresent(device -> {
                    device.commandFinished();
                    devices.save(device);
                });
                try (var context = LogContext.of(devId)) {
                    log.error("Comando não chegou ao broker; device liberado");
                }
            }
            result = new CommandResultResponseDTO(
                request.command().name(), agentResult.publishedTo(), agentResult.failed(), skipped);
        }

        log.info("Comando {} pedido para {} device(s): {} enviado(s), {} ignorado(s), {} com falha no envio", request.command(),
            request.targetDevices().size(), result.publishedTo().size(), skipped.size(), result.failed().size());

        if (actorId != null) {
            auditService.record(actorId, actorUsername, AuditAction.COMMAND_SENT,
                "COMMAND", request.command().name(), request.targetDevices().toString(), true, null);
        }

        return result;
    }

    private void addSkippedRecord(Device device, CommandBatch batch, CommandRequest request, String reason) {
        CommandRecord record = new CommandRecord();
        record.setCommandType(request.command());
        record.setPayload(storedPayload(request.command(), request.params()));
        record.setBatch(batch);
        record.setStatus(CommandStatus.SKIPPED);
        record.setCompletedAt(Instant.now());
        record.setErrorMessage(reason);
        device.addCommandRecord(record);
        devices.save(device);
        try (var context = LogContext.of(device.getDeviceId())) {
            log.warn("Comando ignorado: {}", reason);
        }
    }

    // ─── Listagem de batches (histórico de comandos) ───────────────────────────

    @Transactional(readOnly = true)
    public Page<CommandBatchResponseDTO> listBatches(Pageable pageable) {
        Page<CommandBatch> page = CurrentUser.isAdmin()
                ? commandBatchRepository.findAllByOrderBySentAtDesc(pageable)
                : commandBatchRepository.findAllByKeycloakUserId(CurrentUser.id(), pageable);

        @SuppressWarnings("null")
        List<Long> batchIds = page.getContent().stream().map(CommandBatch::getId).toList();

        Map<Long, Map<CommandStatus, Long>> countsByBatch = new HashMap<>();
        if (!batchIds.isEmpty()) {
            for (CommandRecordRepository.BatchStatusCount row : commandRecordRepository.countStatusesByBatchIds(batchIds)) {
                countsByBatch.computeIfAbsent(row.getBatchId(), k -> new EnumMap<>(CommandStatus.class))
                             .put(row.getStatus(), row.getTotal());
            }
        }

        return page.map(b -> CommandBatchResponseDTO.from(b, countsByBatch.getOrDefault(b.getId(), Map.of())));
    }

    @Transactional(readOnly = true)
    public List<CommandRecordResponseDTO> getBatchRecords(String batchId) {
        commandBatchRepository.findByBatchId(batchId)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.COMMAND_NOT_FOUND,
                        "Batch de comando " + batchId + " não encontrado."));

        List<CommandRecord> records = CurrentUser.isAdmin()
                ? commandRecordRepository.findByBatch_BatchIdOrderByIdAsc(batchId)
                : commandRecordRepository.findByBatchIdVisibleTo(batchId, CurrentUser.id());
        // Same rule as the batch list: nothing the caller can see means no batch for them
        if (records.isEmpty() && !CurrentUser.isAdmin()) {
            throw new ResourceNotFoundException(ErrorCode.COMMAND_NOT_FOUND, "Batch de comando " + batchId + " não encontrado.");
        }

        return records.stream().map(CommandRecordResponseDTO::from).toList();
    }

    private Map<String, Object> buildPayload(DeviceCommands command, Map<String, Object> params) {
        Map<String, Object> payload = new HashMap<>();
        switch (command) {
            case REBOOT -> {
                int delayMs = 3000;
                if (params != null && params.containsKey("delay_ms")) {
                    delayMs = ((Number) params.get("delay_ms")).intValue();
                }
                payload.put("delay_ms", delayMs);
            }
            case WIFI_SWITCH -> { }
            case DEEP_SLEEP -> {
                if (params == null || !params.containsKey("duration_s")) {
                    throw new IllegalArgumentException("DEEP_SLEEP exige 'duration_s' em params.");
                }
                int durationS = ((Number) params.get("duration_s")).intValue();
                if (durationS < 10 || durationS > 259200) {
                    throw new IllegalArgumentException("duration_s deve estar entre 10 e 259200.");
                }
                payload.put("duration_s", durationS);
            }
            case WIFI_SET -> {
                String ssid = wifiField(params, "ssid");
                String password = wifiField(params, "password");
                int ssidBytes = ssid.getBytes(StandardCharsets.UTF_8).length;
                if (ssidBytes < 1 || ssidBytes > 32) {
                    throw new IllegalArgumentException("ssid deve ter de 1 a 32 bytes.");
                }
                if (!password.isEmpty() && (password.length() < 8 || password.length() > 63)) {
                    throw new IllegalArgumentException("password deve ser vazia (rede aberta) ou ter de 8 a 63 caracteres.");
                }
                payload.put("ssid", ssid);
                payload.put("password", password);
            }
            case PLATFORM_SET -> {
                payload.put("mqtt_uri", platformUrl(params, "mqtt_uri", "mqtt|mqtts|ws|wss"));
                payload.put("keycloak_url", platformUrl(params, "keycloak_url", "http|https"));
                payload.put("realm", platformRealm(params));
            }
            default -> {}
        }
        return payload;
    }

    // Same limits the firmware checks
    private static String platformUrl(Map<String, Object> params, String name, String schemes) {
        Object value = params == null ? null : params.get(name);
        String url = value instanceof String text ? text.strip().replaceAll("/+$", "") : "";
        if (url.length() > 200 || !url.matches("(" + schemes + ")://[!-~&&[^\"\\\\:/]][!-~&&[^\"\\\\]]*")) {
            throw new IllegalArgumentException("PLATFORM_SET exige '" + name + "' começando com "
                + schemes.replace("|", ", ") + " (://), sem espaços e com até 200 caracteres.");
        }
        return url;
    }

    private static String platformRealm(Map<String, Object> params) {
        Object value = params == null ? null : params.get("realm");
        if (!(value instanceof String realm) || !realm.matches("[A-Za-z0-9._-]{1,64}")) {
            throw new IllegalArgumentException("PLATFORM_SET exige 'realm' com letras, números, ponto, hífen ou sublinhado.");
        }
        return realm;
    }

    private static String wifiField(Map<String, Object> params, String name) {
        Object value = params == null ? null : params.get(name);
        if (!(value instanceof String text)) {
            throw new IllegalArgumentException("WIFI_SET exige '" + name + "' (texto) em params.");
        }
        if (text.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(name + " não pode ter quebra de linha nem caracteres de controle.");
        }
        return text;
    }

    // What the batch and the records keep: the Wi-Fi password never leaves the request
    static String storedPayload(DeviceCommands command, Map<String, Object> params) {
        if (params == null || params.isEmpty()) return null;
        Map<String, Object> stored = new LinkedHashMap<>();
        switch (command) {
            case WIFI_SET -> {
                stored.put("ssid", params.get("ssid"));
                stored.put("password", "***");
            }
            case PLATFORM_SET -> {
                for (String key : List.of("mqtt_uri", "keycloak_url", "realm")) stored.put(key, params.get(key));
            }
            default -> { return params.toString(); }
        }
        try {
            return JSON.writeValueAsString(stored);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Payload do " + command + " não serializa", e);
        }
    }
}
