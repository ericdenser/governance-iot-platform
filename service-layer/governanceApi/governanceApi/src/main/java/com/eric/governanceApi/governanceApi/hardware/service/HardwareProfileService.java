package com.eric.governanceApi.governanceApi.hardware.service;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import com.eric.governanceApi.governanceApi.audit.Auditable;
import com.eric.governanceApi.governanceApi.audit.domain.AuditAction;
import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.firmware.storage.FirmwareStorageService;
import com.eric.governanceApi.governanceApi.hardware.domain.HardwareFamily;
import com.eric.governanceApi.governanceApi.hardware.domain.HardwareFile;
import com.eric.governanceApi.governanceApi.hardware.domain.HardwareProfile;
import com.eric.governanceApi.governanceApi.hardware.dto.HardwareProfileDTO;
import com.eric.governanceApi.governanceApi.hardware.dto.HardwareProfileRequest;
import com.eric.governanceApi.governanceApi.hardware.repository.HardwareProfileRepository;
import com.eric.governanceApi.governanceApi.shared.exception.ConflictException;
import com.eric.governanceApi.governanceApi.shared.exception.ErrorCode;
import com.eric.governanceApi.governanceApi.shared.exception.ResourceNotFoundException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

// Admin operations on hardware profiles: the catalog of hardware the platform can provision
@Slf4j
@Service
@RequiredArgsConstructor
public class HardwareProfileService {

    private static final int MAX_BOOTLOADER_BYTES = 128 * 1024;
    private static final int MAX_PARTITION_TABLE_BYTES = 4 * 1024;

    private static final Set<String> KNOWN_COMMANDS =
        Arrays.stream(DeviceCommands.values()).map(Enum::name).collect(Collectors.toSet());

    private final HardwareProfileRepository repository;
    private final FirmwareStorageService storage;
    private final ApplicationEventPublisher events;

    @Transactional(readOnly = true)
    public List<HardwareProfileDTO> list() {
        return repository.findAllByOrderByLabelAsc().stream().map(this::toDto).toList();
    }

    @Transactional(readOnly = true)
    public HardwareProfileDTO get(String code) {
        return toDto(load(code));
    }

    @Auditable(action = AuditAction.HARDWARE_PROFILE_CREATED, targetType = "HARDWARE_PROFILE")
    @Transactional
    public HardwareProfileDTO create(HardwareProfileRequest request) {
        if (request.code() == null || request.code().isBlank()) {
            throw new IllegalArgumentException("Informe o código do hardware.");
        }
        if (repository.existsById(request.code())) {
            throw new ConflictException(ErrorCode.HARDWARE_PROFILE_DUPLICATE,
                "Já existe um hardware com o código " + request.code() + ".");
        }
        HardwareProfile profile = new HardwareProfile();
        profile.setCode(request.code());
        apply(profile, request);
        HardwareProfileDTO saved = toDto(repository.save(profile));
        events.publishEvent(new HardwareProfilesChanged(profile.getCode()));
        return saved;
    }

    @Auditable(action = AuditAction.HARDWARE_PROFILE_UPDATED, targetType = "HARDWARE_PROFILE", targetIdArg = 0)
    @Transactional
    public HardwareProfileDTO update(String code, HardwareProfileRequest request) {
        HardwareProfile profile = load(code);
        // Devices and firmwares were built for this family: changing it would break their packages and checks
        if (profile.getFamily() != request.family() && repository.countUsage(code) > 0) {
            throw new ConflictException(ErrorCode.HARDWARE_PROFILE_IN_USE,
                "Hardware em uso: a família não pode mudar. Crie outro hardware.");
        }
        apply(profile, request);
        events.publishEvent(new HardwareProfilesChanged(code));
        return toDto(profile);
    }

    @Auditable(action = AuditAction.HARDWARE_PROFILE_DELETED, targetType = "HARDWARE_PROFILE", targetIdArg = 0)
    @Transactional
    public void delete(String code) {
        HardwareProfile profile = load(code);
        long usage = repository.countUsage(code);
        if (usage > 0) {
            throw new ConflictException(ErrorCode.HARDWARE_PROFILE_IN_USE,
                "Hardware usado por " + usage + " device(s)/firmware(s). Desative em vez de excluir.");
        }
        repository.delete(profile);
        events.publishEvent(new HardwareProfilesChanged(code));
        for (HardwareFile file : HardwareFile.values()) {
            String key = file.keyFor(code);
            if (storage.exists(key)) storage.delete(key);
        }
    }

    @Auditable(action = AuditAction.HARDWARE_FILE_UPLOADED, targetType = "HARDWARE_PROFILE", targetIdArg = 0)
    public HardwareProfileDTO uploadFile(String code, String slug, MultipartFile file) throws IOException {
        HardwareProfile profile = load(code);
        if (profile.getFamily() != HardwareFamily.ESP_IDF) {
            throw new IllegalArgumentException("Só hardware ESP-IDF usa bootloader e tabela de partições.");
        }
        HardwareFile kind = HardwareFile.fromSlug(slug);
        byte[] bytes = file.getBytes();
        String problem = kind == HardwareFile.BOOTLOADER ? checkBootloader(bytes, profile) : checkPartitionTable(bytes);
        if (problem != null) throw new IllegalArgumentException(problem);

        try (InputStream in = file.getInputStream()) {
            storage.store(kind.keyFor(code), in, bytes.length);
        }
        log.info("Hardware {}: {} stored ({} bytes)", code, kind.fileName(), bytes.length);
        return toDto(profile);
    }

    // ── rules ────────────────────────────────────────────────────────────────

    private void apply(HardwareProfile profile, HardwareProfileRequest r) {
        List<String> commands = normalizeCommands(r.commands());
        requireFamilyFields(r);
        profile.setLabel(r.label().trim());
        profile.setFamily(r.family());
        profile.setCommands(String.join(",", commands));
        profile.setImageChipId(r.imageChipId());
        profile.setElfMachine(r.elfMachine());
        profile.setBootloaderOffset(r.bootloaderOffset());
        profile.setPartitionTableOffset(r.partitionTableOffset());
        profile.setNvsOffset(r.nvsOffset());
        profile.setNvsSize(r.nvsSize());
        profile.setOtadataOffset(r.otadataOffset());
        profile.setAppOffset(r.appOffset());
        profile.setFsOffset(r.fsOffset());
        profile.setWifiInPackage(r.wifiInPackage());
        profile.setTempHighC(r.tempHighC());
        profile.setActive(r.active());
    }

    private static List<String> normalizeCommands(List<String> commands) {
        List<String> out = new ArrayList<>();
        for (String c : commands) {
            String cmd = c == null ? "" : c.trim().toUpperCase();
            if (!KNOWN_COMMANDS.contains(cmd)) {
                throw new IllegalArgumentException("Comando desconhecido: " + c + ". Use " + KNOWN_COMMANDS + ".");
            }
            if (!out.contains(cmd)) out.add(cmd);
        }
        return out;
    }

    private static void requireFamilyFields(HardwareProfileRequest r) {
        switch (r.family()) {
            case ESP_IDF -> {
                if (r.imageChipId() == null || r.bootloaderOffset() == null || r.partitionTableOffset() == null
                        || r.nvsOffset() == null || r.nvsSize() == null || r.otadataOffset() == null || r.appOffset() == null) {
                    throw new IllegalArgumentException(
                        "ESP-IDF: informe o chip ID e os endereços de bootloader, partições, NVS (e tamanho), otadata e app.");
                }
            }
            case ESP8266 -> {
                if (r.fsOffset() == null) throw new IllegalArgumentException("ESP8266: informe o endereço do LittleFS.");
            }
            case LINUX -> { }
        }
    }

    // Same header as an app image: magic 0xE9 and the chip id at bytes 12-13
    static String checkBootloader(byte[] bytes, HardwareProfile profile) {
        if (bytes.length < 16 || (bytes[0] & 0xFF) != 0xE9) return "Não é um bootloader ESP-IDF (byte mágico 0xE9 ausente).";
        if (bytes.length > MAX_BOOTLOADER_BYTES) return "Bootloader grande demais (" + bytes.length + " bytes).";
        int chip = (bytes[12] & 0xFF) | ((bytes[13] & 0xFF) << 8);
        if (profile.getImageChipId() != null && chip != profile.getImageChipId()) {
            return "Bootloader compilado para outro chip (chip id " + chip + "); este hardware espera "
                 + profile.getImageChipId() + ".";
        }
        return null;
    }

    // Each entry starts with the magic 0xAA 0x50
    static String checkPartitionTable(byte[] bytes) {
        if (bytes.length < 32 || (bytes[0] & 0xFF) != 0xAA || (bytes[1] & 0xFF) != 0x50) {
            return "Não é uma tabela de partições ESP-IDF (início 0xAA 0x50 ausente).";
        }
        if (bytes.length > MAX_PARTITION_TABLE_BYTES) return "Tabela de partições grande demais (" + bytes.length + " bytes).";
        return null;
    }

    private HardwareProfile load(String code) {
        return repository.findById(code).orElseThrow(() -> new ResourceNotFoundException(
            ErrorCode.HARDWARE_PROFILE_NOT_FOUND, "Hardware " + code + " não encontrado."));
    }

    private HardwareProfileDTO toDto(HardwareProfile p) {
        boolean esp = p.getFamily() == HardwareFamily.ESP_IDF;
        return HardwareProfileDTO.from(p,
            esp && hasFile(p, HardwareFile.BOOTLOADER),
            esp && hasFile(p, HardwareFile.PARTITION_TABLE),
            repository.countUsage(p.getCode()));
    }

    // ESP32-S3 still finds the files uploaded before profiles existed
    private boolean hasFile(HardwareProfile p, HardwareFile file) {
        if (storage.exists(file.keyFor(p.getCode()))) return true;
        return HardwareProfiles.DEFAULT_CODE.equals(p.getCode()) && storage.exists(file.legacyKey());
    }
}
