package com.eric.governanceApi.governanceApi.error.service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import com.eric.governanceApi.governanceApi.error.domain.DeviceError;
import com.eric.governanceApi.governanceApi.error.domain.ErrorStatus;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.error.domain.ErrorRecord;
import com.eric.governanceApi.governanceApi.error.dto.DeviceErrorDTO;
import com.eric.governanceApi.governanceApi.device.repository.DeviceRepository;
import com.eric.governanceApi.governanceApi.error.repository.ErrorRecordRepository;
import com.eric.governanceApi.governanceApi.error.handler.ErrorHandlerInterface;
import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
public class ErrorDispatcherService {
    private final Map<DeviceError, ErrorHandlerInterface> handlers;
    private final DeviceRepository deviceRepository;
    private final ErrorRecordRepository errorRecordRepository;

    @SuppressWarnings("null")
    public ErrorDispatcherService(List<ErrorHandlerInterface> allHandlers, DeviceRepository deviceRepository, ErrorRecordRepository errorRecordRepository) {
        this.handlers = allHandlers.stream()
        .collect(Collectors.toMap(ErrorHandlerInterface::handles, h -> h));   

        this.deviceRepository = deviceRepository;
        this.errorRecordRepository = errorRecordRepository;
    }
    

    public void dispatch(DeviceErrorDTO errorDTO) {
        DeviceError error;

        if (errorDTO.errorCode() == null) {
            log.warn("Error code is null");
            return;
        }
        error = DeviceError.fromCode(errorDTO.errorCode());

        // Mapeou, vemos se existe uma logica de negocio implementada para este erro
        ErrorHandlerInterface handler = handlers.get(error);


        // Se handler for null, apenas registramos o erro
        if (handler == null) {
            log.warn("No handler registered for: {}", error);

            Device device = deviceRepository.findByDeviceId(errorDTO.deviceId()).orElse(null);
            if (device == null) {
                log.warn("Device {} not found — skipping ErrorRecord for error {}", errorDTO.deviceId(), error);
                return;
            }

            log.warn("Saving error record...");

            Instant ts = errorDTO.deviceTimestamp() != null ? errorDTO.deviceTimestamp() : Instant.now();

            ErrorRecord errorRecord = new ErrorRecord();
            errorRecord.setError(DeviceError.fromCode(errorDTO.errorCode()));
            errorRecord.setReportedAt(ts);
            errorRecord.setMessage(errorDTO.errorMsg());
            errorRecord.setDetails(errorDTO.extra());
            errorRecord.setDevice(device);

            device.setLastSeen(ts);
            deviceRepository.save(device);

            if (errorDTO.resolved()) {
                errorRecord.setFixedAt(ts);
                errorRecord.setStatus(ErrorStatus.FIXED);
            }

            errorRecordRepository.save(errorRecord);
            return;
        }

        handler.process(errorDTO);
    }


}
