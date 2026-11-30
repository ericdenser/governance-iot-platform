package com.eric.governanceApi.governanceApi.command.service;

import com.eric.governanceApi.governanceApi.hardware.domain.HardwareProfile;
import com.eric.governanceApi.governanceApi.hardware.service.HardwareProfiles;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.databind.ObjectMapper;

import com.eric.governanceApi.governanceApi.audit.Auditable;
import com.eric.governanceApi.governanceApi.audit.domain.AuditAction;
import com.eric.governanceApi.governanceApi.command.client.AgentClient;
import com.eric.governanceApi.governanceApi.command.domain.CommandBatch;
import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.command.domain.CommandStatus;
import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.command.dto.AgentBroadcastResultDTO;
import com.eric.governanceApi.governanceApi.command.dto.CommandResultResponseDTO;
import com.eric.governanceApi.governanceApi.command.repository.CommandBatchRepository;
import com.eric.governanceApi.governanceApi.command.repository.CommandRecordRepository;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.device.service.Devices;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;
import com.eric.governanceApi.governanceApi.firmware.dto.UpdatePackage;
import com.eric.governanceApi.governanceApi.firmware.service.FirmwareService;

import lombok.extern.slf4j.Slf4j;

// Sends a firmware version to devices: who receives it, who is skipped and why
@Service
@Slf4j
public class UpdateDeployment {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final FirmwareService firmware;
    private final Devices devices;
    private final CommandBatchRepository batches;
    private final CommandRecordRepository records;
    private final AgentClient agent;
    private final HardwareProfiles hardwareProfiles;

    public UpdateDeployment(FirmwareService firmware, Devices devices, CommandBatchRepository batches,
                            CommandRecordRepository records, AgentClient agent, HardwareProfiles hardwareProfiles) {
        this.firmware = firmware;
        this.devices = devices;
        this.batches = batches;
        this.records = records;
        this.agent = agent;
        this.hardwareProfiles = hardwareProfiles;
    }

    @Auditable(action = AuditAction.FIRMWARE_DEPLOYED, targetType = "FIRMWARE", targetIdArg = 0)
    @Transactional
    public CommandResultResponseDTO deploy(String versionId, List<String> targetDevices) throws Exception {

        UpdatePackage update = firmware.prepareUpdate(versionId, targetDevices.size());
        FirmwareVersion v = update.version();
        Map<String, Object> payload = update.payload();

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
        batches.save(batch);

        String fwChip = v.getFirmware().getTargetChip();

        for (String devId : targetDevices) {
            devices.find(devId).ifPresentOrElse(
                device -> {
                    if (!fwChip.equals(device.getChip())) {
                        skipped.add(devId);
                        addSkippedRecord(device, batch, payloadJson, v.getFirmwareVersionId(),
                            "Firmware para " + fwChip + ", device é " + device.getChip() + ".");
                        log.warn("Device {} ignorado. Chip {} incompatível com firmware {}", devId, device.getChip(), fwChip);
                        return;
                    }
                    HardwareProfile hardware = hardwareProfiles.require(device.getChip());
                    if (!hardware.supports(DeviceCommands.UPDATE.name())) {
                        skipped.add(devId);
                        addSkippedRecord(device, batch, payloadJson, v.getFirmwareVersionId(),
                            hardware.getLabel() + " não aceita o comando UPDATE.");
                        log.warn("Device {} ignorado. {} não aceita UPDATE", devId, hardware.getCode());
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
                    CommandRecord tracked = records.save(record);
                    device.startUpdate(v);
                    activeDevs.add(devId);
                    pendingByDeviceId.put(devId, tracked);
                    log.info("Device de ID {} válido, status alterado para COMMAND_PENDING", devId);
                    devices.save(device);
                }, () -> {
                    skipped.add(devId);
                    notFound.add(devId);
                    log.info("Device de ID {} não encontrado, skippando...", devId);
                });
        }

        if (!notFound.isEmpty()) {
            batch.setNotFoundIds(String.join(",", notFound));
            batches.save(batch);
        }

        if (activeDevs.isEmpty()) {
            return new CommandResultResponseDTO(
                DeviceCommands.UPDATE.toString(),
                List.of(),
                List.of(),
                skipped
            );
        }

        AgentBroadcastResultDTO agentResult = agent.broadcastCommands(DeviceCommands.UPDATE, payload, activeDevs);

        // Devices que o agent não conseguiu publicar: fecha o record e libera o device
        for (String devId : agentResult.failed()) {
            CommandRecord record = pendingByDeviceId.get(devId);
            if (record == null) continue;
            record.setStatus(CommandStatus.PUBLISH_FAILED);
            record.setCompletedAt(Instant.now());
            record.setErrorMessage("Falha ao publicar no broker MQTT (agent).");
            devices.find(devId).ifPresent(device -> {
                device.updateAbandoned();
                devices.save(device);
            });
            log.warn("Device {}: publish falhou no agent — record marcado PUBLISH_FAILED e device liberado.", devId);
        }

        return new CommandResultResponseDTO(
            DeviceCommands.UPDATE.toString(),
            agentResult.publishedTo(),
            agentResult.failed(),
            skipped);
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
        devices.save(device);
    }
}
