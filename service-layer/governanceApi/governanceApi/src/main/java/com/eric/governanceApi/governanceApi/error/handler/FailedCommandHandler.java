package com.eric.governanceApi.governanceApi.error.handler;

import java.time.Instant;
import java.util.Optional;

import org.springframework.transaction.annotation.Transactional;

import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.command.service.PendingCommands;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.device.service.Devices;
import com.eric.governanceApi.governanceApi.error.domain.DeviceError;
import com.eric.governanceApi.governanceApi.error.domain.ErrorRecord;
import com.eric.governanceApi.governanceApi.error.domain.ErrorStatus;
import com.eric.governanceApi.governanceApi.error.dto.DeviceErrorDTO;
import com.eric.governanceApi.governanceApi.error.repository.ErrorRecordRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

// The device tried what the command asked, went back to how it was and said why: the pending command failed
@Slf4j
abstract class FailedCommandHandler implements ErrorHandlerInterface {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final DeviceError error;
    private final Devices devices;
    private final ErrorRecordRepository errorRecordRepository;
    private final PendingCommands pendingCommands;

    protected FailedCommandHandler(DeviceError error, Devices devices,
                                   ErrorRecordRepository errorRecordRepository, PendingCommands pendingCommands) {
        this.error = error;
        this.devices = devices;
        this.errorRecordRepository = errorRecordRepository;
        this.pendingCommands = pendingCommands;
    }

    @Override
    public DeviceError handles() { return error; }

    @Override
    @Transactional
    public void process(DeviceErrorDTO errorDTO) {
        Instant ts = errorDTO.deviceTimestamp() != null ? errorDTO.deviceTimestamp() : Instant.now();

        if (errorDTO.resolved()) {
            errorRecordRepository.findLatestByDeviceAndErrorAndStatus(errorDTO.deviceId(), error, ErrorStatus.PENDING)
                .ifPresent(record -> {
                    record.setStatus(ErrorStatus.FIXED);
                    record.setFixedAt(ts);
                    errorRecordRepository.save(record);
                    log.info("Erro do device {} resolvido", error);
                });
            return;
        }

        ErrorRecord errorRecord = new ErrorRecord();
        errorRecord.setError(error);
        errorRecord.setReportedAt(ts);
        errorRecord.setMessage(errorDTO.errorMsg());
        errorRecord.setDetails(errorDTO.extra());

        Optional<Device> found = devices.find(errorDTO.deviceId());
        if (found.isEmpty()) {
            log.warn("Erro {}: device não cadastrado", error);
            errorRecordRepository.save(errorRecord);
            return;
        }
        Device device = found.get();
        device.setLastSeen(ts);
        errorRecord.setDevice(device);

        Optional<CommandRecord> pending = pendingCommands.of(device.getDeviceId());
        if (pending.isPresent()) {
            String reason = reasonOf(errorDTO.extra());
            pending.get().fail(ts, reason == null ? errorDTO.errorMsg() : errorDTO.errorMsg() + " (" + reason + ")");
            device.commandFinished();
        } else {
            log.warn("Device informou {}, mas não há comando pendente no banco", error);
        }
        errorRecordRepository.save(errorRecord);
    }

    private static String reasonOf(String details) {
        if (details == null) return null;
        try {
            JsonNode reason = JSON.readTree(details).get("reason");
            return reason != null && reason.isTextual() ? reason.asText() : null;
        } catch (JsonProcessingException e) {
            return null;
        }
    }
}
