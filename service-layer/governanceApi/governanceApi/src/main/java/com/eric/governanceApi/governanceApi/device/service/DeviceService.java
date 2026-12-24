package com.eric.governanceApi.governanceApi.device.service;

import com.eric.governanceApi.governanceApi.shared.security.CurrentUser;
import com.eric.governanceApi.governanceApi.live.service.HotStateService;

import com.eric.governanceApi.governanceApi.audit.Auditable;
import com.eric.governanceApi.governanceApi.audit.domain.AuditAction;
import com.eric.governanceApi.governanceApi.shared.exception.ErrorCode;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.shared.exception.ConflictException;
import com.eric.governanceApi.governanceApi.shared.exception.ResourceNotFoundException;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;
import com.eric.governanceApi.governanceApi.device.domain.DeviceIdNameProjection;
import com.eric.governanceApi.governanceApi.device.domain.DeviceSummaryProjection;
import com.eric.governanceApi.governanceApi.command.dto.CommandRecordResponseDTO;
import com.eric.governanceApi.governanceApi.command.dto.PendingCommandDTO;
import com.eric.governanceApi.governanceApi.device.dto.DeviceDetailDTO;
import com.eric.governanceApi.governanceApi.device.dto.DeviceMapPositionDTO;
import com.eric.governanceApi.governanceApi.device.dto.DeviceSummaryDTO;
import com.eric.governanceApi.governanceApi.error.dto.ErrorRecordResponseDTO;
import com.eric.governanceApi.governanceApi.event.dto.EventRegistryResponseDTO;
import com.eric.governanceApi.governanceApi.command.service.CommandHistory;
import com.eric.governanceApi.governanceApi.group.service.Groups;
import com.eric.governanceApi.governanceApi.device.repository.DeviceRepository;
import com.eric.governanceApi.governanceApi.error.service.DeviceErrors;
import com.eric.governanceApi.governanceApi.event.service.DeviceEvents;
import com.eric.governanceApi.governanceApi.live.service.HotStateService.LiveState;

import lombok.extern.slf4j.Slf4j;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
public class DeviceService {

    private final DeviceRepository deviceRepository;
    private final CommandHistory commandHistory;
    private final DeviceErrors deviceErrors;
    private final DeviceEvents deviceEvents;
    private final Groups groups;
    private final HotStateService hotStateService;

    public DeviceService(DeviceRepository deviceRepository,
                         CommandHistory commandHistory,
                         DeviceErrors deviceErrors,
                         DeviceEvents deviceEvents,
                         Groups groups, HotStateService hotStateService) {
        this.deviceRepository = deviceRepository;
        this.commandHistory = commandHistory;
        this.deviceErrors = deviceErrors;
        this.deviceEvents = deviceEvents;
        this.groups = groups;
        this.hotStateService = hotStateService;
    }
    
    @Transactional(readOnly = true)
    public Page<DeviceSummaryDTO> listAll(Pageable pageable, String search, DeviceStatus status) {
        String normalizedSearch = (search == null || search.isBlank()) ? null : search.trim();

        Page<DeviceSummaryProjection> rows;
        if (CurrentUser.isAdmin()) {
            rows = deviceRepository.findAllSummaries(normalizedSearch, status, pageable);
        } else {
            String actorId = CurrentUser.id();
            if (actorId == null) return Page.empty(pageable);
            rows = deviceRepository.findSummariesByUserGroups(actorId, normalizedSearch, status, pageable);
        }


        @SuppressWarnings("null")
        List<String> pageIds = rows.map(DeviceSummaryProjection::deviceId).getContent();
        Map<String, LiveState> live = hotStateService.getLiveBulk(pageIds);
        Map<String, PendingCommandDTO> pending = commandHistory.pendingOf(pageIds);

        return rows.map(row -> {
            LiveState lv = live.getOrDefault(row.deviceId(), LiveState.empty());
            return new DeviceSummaryDTO(
                row.deviceId(),
                row.name(),
                row.status(),
                row.health(),
                row.healthReason(),
                row.chip(),
                row.hardwareModel(),
                row.macAddress(),
                row.firmwareId(),
                row.firmwareName(),
                row.firmwareVersionId(),
                row.version(),
                row.createdAt(),
                row.lastSeen(),
                row.issuedByActorId(),
                row.issuedByUsername(),
                lv.batteryMv(),
                lv.batteryTs(),
                lv.rssi(),
                lv.rssiTs(),
                lv.tempC(),
                lv.tempTs(),
                pending.get(row.deviceId())
            );
        });
    }

    
    // Payload minimal pro mapa em tempo real. Retorna só devices com coord válida
    // (lat e lon presentes no Hash). RBAC igual ao listAll.
     
     // Sem paginação: mapa consome tudo do escopo. Se o escopo do tiver 10k devices, ainda é 1 pipeline Redis + 1 query Postgres. Pensar em solucao melhor 
    @Transactional(readOnly = true)
    public List<DeviceMapPositionDTO> listMapPositions() {
        List<DeviceIdNameProjection> scope;
        if (CurrentUser.isAdmin()) {
            scope = deviceRepository.findAllIdAndNames();
        } else {
            String actorId = CurrentUser.id();
            if (actorId == null) return List.of();
            scope = deviceRepository.findIdAndNamesByUserGroups(actorId);
        }
        if (scope.isEmpty()) return List.of();

        Map<String, String> nameById = new HashMap<>();
        for (DeviceIdNameProjection p : scope) nameById.put(p.deviceId(), p.name());

        Map<String, LiveState> live = hotStateService.getLiveBulk(List.copyOf(nameById.keySet()));

        return live.entrySet().stream()
                .filter(e -> e.getValue().latitude() != null && e.getValue().longitude() != null)
                .map(e -> new DeviceMapPositionDTO(
                        e.getKey(),
                        nameById.get(e.getKey()),
                        e.getValue().latitude(),
                        e.getValue().longitude(),
                        e.getValue().lastSeen(),
                        e.getValue().status(),
                        e.getValue().batteryMv(),
                        e.getValue().batteryTs()))
                .toList();
    }

    @Transactional(readOnly = true)
    public DeviceDetailDTO getDevice(String deviceId) {

        Device device = deviceRepository.findWithFirmwareByDeviceId(deviceId)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.DEVICE_NOT_FOUND, "Device " + deviceId + " não encontrado."));

        if (!CurrentUser.isAdmin() && !canAccessDevice(device)) {
            // 404 pra não vazar existência do device pra quem não tem acesso
            throw new ResourceNotFoundException(ErrorCode.DEVICE_NOT_FOUND, "Device " + deviceId + " não encontrado.");
        }

        LiveState live = hotStateService.getLive(deviceId);

        return DeviceDetailDTO.from(device, live);
    }

    @Transactional(readOnly = true)
    public Set<String> getAccessibleDeviceIds() {
        List<String> ids;
        if (CurrentUser.isAdmin()) {
            ids = deviceRepository.findAllDeviceIds();
        } else {
            String actorId = CurrentUser.id();
            if (actorId == null) return Collections.emptySet();
            ids = deviceRepository.findDeviceIdsByUserGroups(actorId);
        }
        return new HashSet<>(ids);
    }

    @Transactional(readOnly = true)
    public Page<CommandRecordResponseDTO> getCommands(String deviceId, Pageable pageable) {
        Device device = deviceRepository.findByDeviceId(deviceId)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.DEVICE_NOT_FOUND, "Device " + deviceId + " não encontrado."));
        if (!CurrentUser.isAdmin() && !canAccessDevice(device)) {
            throw new ResourceNotFoundException(ErrorCode.DEVICE_NOT_FOUND, "Device " + deviceId + " não encontrado.");
        }
        return commandHistory.of(deviceId, pageable);
    }

    @Transactional(readOnly = true)
    public Page<ErrorRecordResponseDTO> getErrors(String deviceId, Pageable pageable) {
        Device device = deviceRepository.findByDeviceId(deviceId)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.DEVICE_NOT_FOUND, "Device " + deviceId + " não encontrado."));
        if (!CurrentUser.isAdmin() && !canAccessDevice(device)) {
            throw new ResourceNotFoundException(ErrorCode.DEVICE_NOT_FOUND, "Device " + deviceId + " não encontrado.");
        }
        return deviceErrors.of(deviceId, pageable);
    }

    @Transactional(readOnly = true)
    public Page<EventRegistryResponseDTO> getEvents(String deviceId, Pageable pageable) {
        Device device = deviceRepository.findByDeviceId(deviceId)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.DEVICE_NOT_FOUND, "Device " + deviceId + " não encontrado."));
        if (!CurrentUser.isAdmin() && !canAccessDevice(device)) {
            throw new ResourceNotFoundException(ErrorCode.DEVICE_NOT_FOUND, "Device " + deviceId + " não encontrado.");
        }
        return deviceEvents.of(deviceId, pageable);
    }

    @Auditable(action = AuditAction.DEVICE_DELETED, targetType = "DEVICE", targetIdArg = 0)
    @Transactional
    public void deleteDevice(String deviceUUID) {
        if (!CurrentUser.isAdmin()) {
            throw new SecurityException("Admin only feature");
        }
        Device device = deviceRepository.findByDeviceId(deviceUUID).orElseThrow(() ->
                new ResourceNotFoundException(ErrorCode.DEVICE_NOT_FOUND, "Device " + deviceUUID + " não encontrado."));

        if (device.getStatus() != DeviceStatus.REVOKED) {
            throw new ConflictException(ErrorCode.DEVICE_NOT_REVOKED,
                "Device " + deviceUUID + " precisa estar REVOKED para ser deletado (status atual: " + device.getStatus() + ").");
        }

        FirmwareVersion fw = device.getFirmwareVersion();
        if (fw != null) fw.released();

        Long deviceDbId = device.getId();
        groups.removeDevice(deviceDbId);
        deviceErrors.deleteOf(deviceDbId);
        deviceEvents.deleteOf(deviceDbId);
        int orphanedBatches = commandHistory.deleteOf(deviceDbId);

        deviceRepository.delete(device);
        hotStateService.evict(deviceUUID);
        log.info("Device '{}' deletado (histórico de eventos, comandos, erros, memberships e hot state removidos). Batches orfaos removidos: {}",
                 deviceUUID, orphanedBatches);
    }

    // ── Access helpers ────────────────────────────────────────────────────────

    private boolean canAccessDevice(Device device) {
        return groups.canSee(CurrentUser.id(), device.getDeviceId());
    }
}
