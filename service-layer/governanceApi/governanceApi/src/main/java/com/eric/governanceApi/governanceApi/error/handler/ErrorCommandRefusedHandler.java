package com.eric.governanceApi.governanceApi.error.handler;

import java.time.Instant;
import java.util.Optional;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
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

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

// The firmware refused the command (unknown, unsupported or invalid): it fails now, not at the timeout
@Component
@Slf4j
@RequiredArgsConstructor
public class ErrorCommandRefusedHandler implements ErrorHandlerInterface {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Devices devices;
    private final ErrorRecordRepository errorRecordRepository;
    private final PendingCommands pendingCommands;

    @Override
    public DeviceError handles() { return DeviceError.COMMAND_RESPONSE_INVALID; }

    @Override
    @Transactional
    public void process(DeviceErrorDTO errorDTO) {
        if (errorDTO.resolved()) return;

        Instant ts = errorDTO.deviceTimestamp() != null ? errorDTO.deviceTimestamp() : Instant.now();

        ErrorRecord errorRecord = new ErrorRecord();
        errorRecord.setError(DeviceError.COMMAND_RESPONSE_INVALID);
        errorRecord.setStatus(ErrorStatus.NOT_FIXABLE);
        errorRecord.setReportedAt(ts);
        errorRecord.setMessage(errorDTO.errorMsg());
        errorRecord.setDetails(errorDTO.extra());

        Optional<Device> found = devices.find(errorDTO.deviceId());
        if (found.isEmpty()) {
            log.warn("Device {} não encontrado para COMMAND_RESPONSE_INVALID", errorDTO.deviceId());
            return;
        }
        Device device = found.get();
        device.setLastSeen(ts);
        errorRecord.setDevice(device);

        String refused = refusedCommand(errorDTO.extra());
        Optional<CommandRecord> pending = pendingCommands.of(device.getDeviceId())
            .filter(record -> refused == null || record.getCommandType().name().equalsIgnoreCase(refused));
        if (pending.isPresent()) {
            pending.get().fail(ts, errorDTO.errorMsg());
            if (pending.get().getCommandType() == DeviceCommands.UPDATE) device.updateAbandoned();
            else device.commandFinished();
        } else {
            log.warn("Device {} recusou {} sem comando pendente correspondente", device.getDeviceId(), refused);
        }
        errorRecordRepository.save(errorRecord);
    }

    // Older firmwares do not say which command: null means "the pending one"
    private static String refusedCommand(String details) {
        if (details == null) return null;
        try {
            JsonNode command = JSON.readTree(details).get("command");
            return command != null && command.isTextual() ? command.asText() : null;
        } catch (JsonProcessingException e) {
            return null;
        }
    }
}
