package com.eric.governanceApi.governanceApi.error.handler;

import java.time.Instant;
import java.util.Optional;

import org.springframework.stereotype.Component;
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

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

// The device could not move to its backup network and went back: the pending WIFI_SWITCH failed
@Component
@Slf4j
@RequiredArgsConstructor
public class ErrorWifiSwitchFailedHandler implements ErrorHandlerInterface {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Devices devices;
    private final ErrorRecordRepository errorRecordRepository;
    private final PendingCommands pendingCommands;

    @Override
    public DeviceError handles() { return DeviceError.WIFI_SWITCH_FAILED; }

    @Override
    @Transactional
    public void process(DeviceErrorDTO errorDTO) {
        Instant ts = errorDTO.deviceTimestamp() != null ? errorDTO.deviceTimestamp() : Instant.now();

        if (errorDTO.resolved()) {
            errorRecordRepository.findLatestByDeviceAndErrorAndStatus(
                errorDTO.deviceId(), DeviceError.WIFI_SWITCH_FAILED, ErrorStatus.PENDING
            ).ifPresent(record -> {
                record.setStatus(ErrorStatus.FIXED);
                record.setFixedAt(ts);
                errorRecordRepository.save(record);
            });
            return;
        }

        ErrorRecord errorRecord = new ErrorRecord();
        errorRecord.setError(DeviceError.WIFI_SWITCH_FAILED);
        errorRecord.setReportedAt(ts);
        errorRecord.setMessage(errorDTO.errorMsg());
        errorRecord.setDetails(errorDTO.extra());

        Optional<Device> found = devices.find(errorDTO.deviceId());
        if (found.isEmpty()) {
            log.warn("Device {} não encontrado para WIFI_SWITCH_FAILED", errorDTO.deviceId());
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
            log.warn("Device {} reportou WIFI_SWITCH_FAILED sem comando pendente", device.getDeviceId());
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
