package com.eric.eventhandler.event_handler.service;

import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Service;

import com.eric.eventhandler.event_handler.enums.DeviceState;
import com.eric.eventhandler.event_handler.enums.EventType;
import com.eric.eventhandler.event_handler.model.dto.StatusDTO;
import com.eric.eventhandler.event_handler.model.entity.DeviceEvent;
import com.eric.eventhandler.event_handler.model.entity.DeviceSnapshot;
import com.eric.eventhandler.event_handler.repository.SnapshotRepository;

import lombok.extern.slf4j.Slf4j;


// Detecta se o ultimo estado do device gera algum evento
@Service
@Slf4j
public class TransitionDetector {

    private final SnapshotRepository snapshotRepository;

    // Último estado conhecido por device, em memória.
    private final Map<String, CachedState> lastKnown = new ConcurrentHashMap<>();
    private volatile StatusDTO lastLogged;

    public TransitionDetector (SnapshotRepository snapshotRepository) {
        this.snapshotRepository = snapshotRepository;
    }


    // Event for this status, without changing the known state: remember() runs only once the event is in the outbox
    public DeviceEvent detect(StatusDTO dto) {
        CachedState previous = previous(dto.deviceId());

        DeviceEvent event = detectTransition(dto, previous.status());
        // Segundo check - só dispara se sensores mudaram e operational
        if (event == null) event = detectSensorChange(dto, previous);

        // While the database is down the consumer calls again with the same object: one line is enough
        if (dto != lastLogged) logChange(dto, previous, event);
        lastLogged = dto;
        return event;
    }

    // The path of the device, even when the new state is not an event for the platform
    private static void logChange(StatusDTO dto, CachedState previous, DeviceEvent event) {
        Object before = previous.status() != null ? previous.status() : "nenhum";
        if (event == null) {
            if (dto.status() != previous.status()) log.info("Estado do device: {}, antes {}", dto.status(), before);
        } else if (event.getEventType() == EventType.DEVICE_SENSOR_STATUS_CHANGED) {
            log.info("Sensores ativos: [{}], antes [{}]", dto.activeSensors(), previous.activeSensors());
        } else {
            log.info("Evento {} detectado (estado {}, antes {})", event.getEventType(), dto.status(), before);
        }
    }

    public void remember(StatusDTO dto) {
        CachedState previous = previous(dto.deviceId());
        // Persiste só quando algo relevante mudou
        CachedState current = CachedState.from(dto, sensorsAfter(dto, previous.activeSensors()));
        if (!current.equals(previous)) {
            DeviceSnapshot deviceSnapshot = new DeviceSnapshot();
            deviceSnapshot.setDeviceId(dto.deviceId());
            deviceSnapshot.updateFrom(dto, current.activeSensors());
            snapshotRepository.save(deviceSnapshot);
        }
        lastKnown.put(dto.deviceId(), current);
    }

    // Only OPERATIONAL knows the sensors: a boot reports none until they are discovered
    private static String sensorsAfter(StatusDTO dto, String known) {
        return dto.status() == DeviceState.OPERATIONAL ? dto.activeSensors() : known;
    }

    private CachedState previous(String deviceId) {
        CachedState previous = lastKnown.get(deviceId);
        if (previous != null) return previous;
        // única leitura do Postgres por device após boot
        return snapshotRepository.findById(deviceId)
                .map(CachedState::from)
                .orElseGet(() -> {
                    log.debug("Primeiro status deste device");
                    return CachedState.MISSING;
                });
    }

    private DeviceEvent detectSensorChange(StatusDTO dto, CachedState previous) {
        String previousSensors = previous.activeSensors();
        String currentSensors = dto.activeSensors();
        // The platform resets the sensors when the version changes: it needs the list even if nothing changed
        boolean newVersion = previous.status() == DeviceState.OTA_SUCCESSFUL
                                || previous.status() == DeviceState.FIRMWARE_ROLLBACK;

        boolean emptyReports = (currentSensors == null || currentSensors.isBlank()) 
                                && (previousSensors == null || previousSensors.isBlank());

        boolean sensorsChanged = newVersion || !Objects.equals(previousSensors, currentSensors);
        boolean isOperational = dto.status() == DeviceState.OPERATIONAL;

        if (isOperational && sensorsChanged && !emptyReports) {
            DeviceEvent event = buildEvent(EventType.DEVICE_SENSOR_STATUS_CHANGED, dto, dto.status(), dto.status());
            event.setDetails(sensorDiff(previousSensors, currentSensors));
            return event;
        }
        return null;
    }

    // {"added": [...], "removed": [...]} between two activeSensors CSVs
    static Map<String, Object> sensorDiff(String previous, String current) {
        Set<String> before = csvToSet(previous);
        Set<String> after = csvToSet(current);
        List<String> added = after.stream().filter(c -> !before.contains(c)).toList();
        List<String> removed = before.stream().filter(c -> !after.contains(c)).toList();
        Map<String, Object> details = new HashMap<>();
        details.put("added", added);
        details.put("removed", removed);
        return details;
    }

    private static Set<String> csvToSet(String csv) {
        Set<String> out = new LinkedHashSet<>();
        if (csv == null) return out;
        Arrays.stream(csv.split(",")).map(String::trim).filter(c -> !c.isEmpty()).forEach(out::add);
        return out;
    }

    private DeviceEvent detectTransition(StatusDTO dto, DeviceState previousState) {

        DeviceState currentState = dto.status();

        DeviceEvent event = null;

        switch (currentState) {

            case PROVISIONING_SUCCESS:

                // device em provisioning ainda nao tem registros de status, ou seja, previous state deve ser null
                if (previousState == null) {

                    event = buildEvent(
                            EventType.DEVICE_PROVISIONED,
                            dto,
                            previousState,
                            currentState);
                }

                break;

            case OTA_SUCCESSFUL:

                if (previousState != DeviceState.OTA_SUCCESSFUL) {

                    event = buildEvent(
                            EventType.DEVICE_UPDATED,
                            dto,
                            previousState,
                            currentState);
                }

                break;

            case FIRMWARE_ROLLBACK:

                Map<String, Object> params =
                    dto.params() != null
                        ? new HashMap<>(dto.params())
                        : new HashMap<>();

                boolean modified = false;

                if (!params.containsKey("invalid_ver")) {
                    log.warn("Rollback sem a versão que falhou (invalid_ver)");
                    params.put("invalid_ver", 0);
                    modified = true;
                }

                if (!params.containsKey("reason")) {
                    log.warn("Rollback sem o motivo (reason)");
                    params.put("reason", "unknown");
                    modified = true;
                }

                if (modified) {
                    StatusDTO newDto = new StatusDTO(
                        dto.deviceId(),
                        dto.mac(),
                        dto.firmwareVersion(),
                        dto.ssid(),
                        currentState,
                        params,
                        dto.deviceTimestamp(),
                        dto.activeSensors()
                    );

                    event = buildEvent(
                        EventType.DEVICE_FIRMWARE_ROLLBACK,
                        newDto,
                        previousState,
                        currentState
                    );

                    break;
                }

                // fluxo normal quando todos os parâmetros existem
                event = buildEvent(
                    EventType.DEVICE_FIRMWARE_ROLLBACK,
                    dto,
                    previousState,
                    currentState
                );
                break;

            case COMMAND_COMPLETE:

                event = buildEvent(
                    EventType.DEVICE_COMMAND_COMPLETE,
                    dto,
                    previousState, 
                    currentState);
                break;

            case CRITICAL_BATTERY:
                event = buildEvent(
                    EventType.DEVICE_CRITICAL_BATTERY,
                    dto, 
                    previousState, 
                    currentState);
                break;
            
            case OPERATIONAL:
                if (previousState == DeviceState.CRITICAL_BATTERY) {
                    event = buildEvent(
                        EventType.DEVICE_BATTERY_RECOVERED,
                        dto, 
                        previousState, 
                        currentState);
                }
                break;
             default:
                break;
        }
        return event;
    }



    private DeviceEvent buildEvent(EventType type, StatusDTO dto,
                                DeviceState previousStatus, DeviceState newStatus) {
    return DeviceEvent.builder()
            .eventType(type)
            .deviceId(dto.deviceId())
            .previousStatus(previousStatus)
            .newStatus(newStatus)
            .deviceInfo(dto)
            .timestamp(dto.deviceTimestamp() != null ? dto.deviceTimestamp() : Instant.now())
            .build();
    }



 // Campos comparados pra decidir se o snapshot precisa ir pro Postgres.
    private record CachedState(DeviceState status, String activeSensors,
                               String firmwareVersion, String ssid, String mac) {

        static final CachedState MISSING = new CachedState(null, null, null, null, null);

        static CachedState from(DeviceSnapshot s) {
            return new CachedState(s.getStatus(), s.getActiveSensors(),
                    s.getFirmwareVersion(), s.getSsid(), s.getMac());
        }

        static CachedState from(StatusDTO dto, String activeSensors) {
            return new CachedState(dto.status(), activeSensors,
                    dto.firmwareVersion(), dto.ssid(), dto.mac());
        }
    }

    
}
