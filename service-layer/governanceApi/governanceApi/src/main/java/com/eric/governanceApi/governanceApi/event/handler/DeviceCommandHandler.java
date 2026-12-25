package com.eric.governanceApi.governanceApi.event.handler;

import java.util.Optional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.stereotype.Component;

import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.event.domain.EventType;
import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.event.domain.EventRegistry;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;
import com.eric.governanceApi.governanceApi.event.dto.DeviceEventWebhookDTO;
import com.eric.governanceApi.governanceApi.command.service.PendingCommands;
import com.eric.governanceApi.governanceApi.device.service.Devices;
import com.eric.governanceApi.governanceApi.event.repository.EventRegistryRepository;
import com.eric.governanceApi.governanceApi.firmware.service.FirmwareVersions;

import org.springframework.transaction.annotation.Transactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Component
@Slf4j
@RequiredArgsConstructor
public class DeviceCommandHandler implements DeviceEventHandler{
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Devices devices;
    private final EventRegistryRepository eventRegistryRepository;
    private final FirmwareVersions firmwareVersions;
    private final PendingCommands pendingCommands;


    @Override
    public EventType handles() {return EventType.DEVICE_COMMAND_COMPLETE; }

    @Override
    @Transactional
    public void process(DeviceEventWebhookDTO event) {

        EventRegistry eventRegistry = new EventRegistry();
        eventRegistry.setEventName(event.eventType());
        eventRegistry.setPreviousStatus(event.previousStatus());
        eventRegistry.setNewStatus(event.newStatus());
        eventRegistry.setOcurredAt(event.timestamp());

        Optional<Device> deviceOptional = devices.find(event.deviceId());

        // Se não existe este device
        if (deviceOptional.isEmpty()) {
            eventRegistry.setDevice(null);
            eventRegistry.setResultMessage("Device de ID [" + event.deviceId() + "] não encontrado.");
            eventRegistryRepository.save(eventRegistry);
            return;
        }

        Device device = deviceOptional.get();
        device.setLastSeen(event.timestamp());
        eventRegistry.setDevice(device);

        // Se não estava com status válido
        if (!device.isWaitingCommand()) {
            
            eventRegistry.setResultMessage("Device de ID [" + device.getDeviceId() + "] não possuia status válido [COMMAND_PENDING].");
            eventRegistryRepository.save(eventRegistry);
            return;
        }


        Optional<CommandRecord> pendingCommand = pendingCommands.of(device.getDeviceId());
        
        if (!pendingCommand.isPresent()) {
            log.warn("Device confirmou um comando, mas não há nenhum pendente no banco");

            device.commandFinished();
            return;
        }

        CommandRecord record = pendingCommand.get();
        record.complete(event.timestamp());
        device.commandFinished();

        if (record.getCommandType() == DeviceCommands.WIFI_SET) {
            device.wifiBackupSet(ssidOf(record.getPayload()));
        } else if (record.getCommandType() == DeviceCommands.WIFI_SWITCH) {
            device.wifiSwitched();
        }
    


        // SE FOI ROLLBACK
        if (record.getCommandType() == DeviceCommands.FIRMWARE_ROLLBACK) {

            FirmwareVersion currentFirmware = device.getFirmwareVersion();
            FirmwareVersion previousFirmware = device.getPreviousFirmwareVersion();

            if (currentFirmware != null) currentFirmware.released();

            String reportedVersion = event.deviceInfo().firmwareVersion(); // versão que o esp está agora (reportado em seu payload)
            FirmwareVersion rolledBackTo = null;

            if (previousFirmware != null && previousFirmware.getVersion().equals(reportedVersion)) {
                rolledBackTo = previousFirmware;
            } else {
                // fallback: ESP reportou versão diferente do esperado — busca pela família do previous
                String firmwareId = previousFirmware != null ? previousFirmware.getFirmware().getFirmwareId() : null;
                if (firmwareId != null) {
                    rolledBackTo = firmwareVersions.find(firmwareId, reportedVersion)
                        .orElse(null);
                }
                log.warn("Rollback: device reportou v{}, a versão anterior registrada era v{} ({})",
                        reportedVersion,
                        previousFirmware != null ? previousFirmware.getVersion() : "nenhuma",
                        rolledBackTo != null ? "encontrada no cadastro" : "não está no cadastro");
            }

            if (rolledBackTo != null) {
                device.rolledBackTo(rolledBackTo);
                rolledBackTo.installed();
                log.info("Rollback concluído: device voltou para v{}", reportedVersion);
            } else {
                log.warn("Rollback concluído, mas v{} não está no cadastro de firmwares", reportedVersion);
                device.runsUnknownVersion();
            }
        }

        eventRegistry.setCompleted(true);
        eventRegistry.setResultMessage("Device de ID " + device.getDeviceId() + " executou o comando [" + record.getCommandType().toString() + "] com sucesso!");

        eventRegistryRepository.save(eventRegistry);


    }

    // SSID kept in the masked WIFI_SET payload ({"ssid":...,"password":"***"})
    private static String ssidOf(String payload) {
        if (payload == null) return null;
        try {
            JsonNode ssid = JSON.readTree(payload).get("ssid");
            return ssid != null && ssid.isTextual() ? ssid.asText() : null;
        } catch (JsonProcessingException e) {
            log.warn("Payload do WIFI_SET ilegível: {}", e.getMessage());
            return null;
        }
    }
}
