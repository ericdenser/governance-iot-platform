package com.eric.governanceApi.governanceApi.event.handler;

import java.util.Optional;

import org.springframework.stereotype.Component;

import com.eric.governanceApi.governanceApi.error.domain.DeviceError;
import com.eric.governanceApi.governanceApi.event.domain.EventType;
import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.event.domain.EventRegistry;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;
import com.eric.governanceApi.governanceApi.event.dto.DeviceEventWebhookDTO;
import com.eric.governanceApi.governanceApi.command.service.PendingCommands;
import com.eric.governanceApi.governanceApi.device.service.Devices;
import com.eric.governanceApi.governanceApi.error.service.DeviceErrors;
import com.eric.governanceApi.governanceApi.event.repository.EventRegistryRepository;
import com.eric.governanceApi.governanceApi.firmware.service.FirmwareVersions;

import org.springframework.transaction.annotation.Transactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Component
@Slf4j
@RequiredArgsConstructor
public class DeviceUpdatedHandler implements DeviceEventHandler {
    private final Devices devices;
    private final EventRegistryRepository eventRegistryRepository;
    private final DeviceErrors deviceErrors;
    private final PendingCommands pendingCommands;
    private final FirmwareVersions firmwareVersions;

    public EventType handles() { return EventType.DEVICE_UPDATED; }

    // usar transactional
    @Transactional
    public void process(DeviceEventWebhookDTO event) {

        log.info("PROCESSANDO EVENTO {} PARA DEVICE ID-> {}", this.handles().toString(), event.deviceId());

        EventRegistry eventRegistry = new EventRegistry();
        eventRegistry.setEventName(event.eventType());
        eventRegistry.setPreviousStatus(event.previousStatus());
        eventRegistry.setNewStatus(event.newStatus());
        eventRegistry.setOcurredAt(event.timestamp());
        
        Optional<Device> deviceOptional = devices.find(event.deviceId());
        

        // Device remetente não encontrado
        if(!deviceOptional.isPresent()) {
            log.warn("Device de ID {} não encontrado.", event.deviceId());
            eventRegistry.setDevice(null);
            eventRegistry.setResultMessage("Device de ID ["+ event.deviceId() + "] não encontrado.");
            eventRegistryRepository.save(eventRegistry);
            return;
        }   

        Device device = deviceOptional.get();
        eventRegistry.setDevice(device);
        device.setLastSeen(event.timestamp());


        // ESTADO INVÁLIDO
        if (!device.isWaitingCommand()) {
            log.warn("Device de ID {} não estava com status de COMMAND_PENDING. STATUS atual: {}", device.getDeviceId(), device.getStatus());
            eventRegistry.setResultMessage("Device de ID " + device.getDeviceId() + " não estava com status COMMAND_PENDING (estava " + device.getStatus() + ").");
            eventRegistryRepository.save(eventRegistry);
            return;
        }

        // atualiza firmware antigo
        FirmwareVersion previous_firmware = device.getFirmwareVersion();
        if (previous_firmware != null) previous_firmware.released();

        // Resolve o firmware alvo pelo firmwareId gravado no CommandRecord 
        FirmwareVersion current_firmware = null;
        String current_firmware_version = event.deviceInfo().firmwareVersion();

        Optional<CommandRecord> pendingForFirmware = pendingCommands.of(device.getDeviceId());

        @SuppressWarnings("null")
        String targetVersionId = pendingForFirmware.map(CommandRecord::getTargetVersionId).orElse(null);
        Optional<FirmwareVersion> newVersion = targetVersionId != null
                ? firmwareVersions.find(targetVersionId)
                : Optional.empty();

        if (!newVersion.isPresent()) {
            log.warn("Device de ID {} atualizou para uma versão não registrada [v{}].", event.deviceId(), current_firmware_version);
            eventRegistry.setResultMessage("Device de ID " + device.getDeviceId() + "atualizou para uma versão não registrada [v" + current_firmware_version + "]");
            device.runsUnknownVersion();
            eventRegistryRepository.save(eventRegistry);
            return;
        }

        // Promove: previous = current, current = new (attempted), attempted = null
        current_firmware = newVersion.get();

        device.updatedTo(current_firmware);
        current_firmware.installed();
        
        log.info("Device de ID {} atualizou para a versão [v{}] com sucesso!.", event.deviceId(), current_firmware_version);
        eventRegistry.setResultMessage("Device de ID " + device.getDeviceId() + "atualizou para a versão [v" + current_firmware_version + "] com sucesso!!");
        eventRegistry.setCompleted(true);

        eventRegistryRepository.save(eventRegistry);

        // Atualiza no registro de comandos (reutiliza o Optional já carregado acima)
        if (!pendingForFirmware.isPresent()) {
            log.warn("Device de ID {} confirmou execução, mas não há comandos PENDING no banco", device.getDeviceId());
            return;
        }

        CommandRecord record = pendingForFirmware.get();
        record.complete(event.timestamp());
        deviceErrors.resolveLatest(device.getDeviceId(), DeviceError.OTA_FAIL, event.timestamp());


    }

}
