package com.eric.governanceApi.governanceApi.device.domain;

import com.eric.governanceApi.governanceApi.shared.event.AccessFingerprinted;
import com.eric.governanceApi.governanceApi.shared.event.AccessRemovalListener;
import jakarta.persistence.EntityListeners;

import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareSensorConfig;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.hibernate.annotations.ColumnDefault;
import lombok.Data;
import jakarta.persistence.CascadeType;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.MapKeyColumn;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OneToOne;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.NoArgsConstructor;

@Entity
@EntityListeners(AccessRemovalListener.class)
@Table(name = "devices")
@Data
@NoArgsConstructor
public class Device implements AccessFingerprinted {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "device_id", unique = true, nullable = false, updatable = false)
    private String deviceId;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "firmware_version_id")
    private FirmwareVersion firmwareVersion;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "previous_firmware_version_id")
    private FirmwareVersion previousFirmwareVersion;

    // Target version of a ongoing OTA — set on deploy, cleared on success/rollback/timeout
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "attempted_firmware_version_id")
    private FirmwareVersion attemptedFirmwareVersion;

    @Column(name = "mac_address", unique = true)
    private String macAddress;

    @Column(name = "keycloak_internal_id", length = 64)
    private String keycloakInternalId;

    @Column(nullable = false)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private DeviceStatus status;

    @Column(name = "created_at")
    private Instant createdAt = Instant.now();

    // Atualizado pelos eventos DEVICE_HEALTH_* do event-handler
    @Enumerated(EnumType.STRING)
    @ColumnDefault("'OK'")
    @Column(nullable = false, length = 20)
    private DeviceHealth health = DeviceHealth.OK;

    // Motivos separados por virgula (LOW_BATTERY,HIGH_TEMP); null quando OK
    @Column(name = "health_reason", length = 100)
    private String healthReason;

    // Definido no registro (pacote de flash); o OTA so aceita firmware do mesmo chip
    // Code of a hardware profile (hardware module)
    @ColumnDefault("'ESP32_S3'")
    @Column(nullable = false, length = 32)
    private String chip = "ESP32_S3";

    // Board name reported by the device at activation; null when it does not report one
    @Column(name = "hardware_model", length = 64)
    private String hardwareModel;

    // Wi-Fi network names the device stores (passwords never reach the platform)
    @Column(name = "wifi_ssid", length = 32)
    private String wifiSsid;

    @Column(name = "backup_ssid", length = 32)
    private String backupSsid;

    // Sub UUID of the operator who generated the flash package that provisioned this device. 
    @Column(name = "issued_by_actor_id", length = 36)
    private String issuedByActorId;

    // Username snapshot of that operator at provisioning time. 
    @Column(name = "issued_by_username", length = 150)
    private String issuedByUsername;

    @Column(name = "last_seen")
    private Instant lastSeen;

    //========= LiveState via Redis Hash on HotStatePersistenceScheduler.
    // Updated each 5 min 
    @Column(name = "last_latitude")
    private Double lastLatitude;

    @Column(name = "last_longitude")
    private Double lastLongitude;

    @Column(name = "last_seen_persisted_at")
    private Instant lastSeenPersistedAt;
    //=======================================


    @OneToMany(mappedBy = "targetDevice", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<CommandRecord> commandRecords = new ArrayList<>();

    @OneToOne(mappedBy = "device", cascade = CascadeType.ALL)
    private ProvisioningToken provisioningToken;

    @ElementCollection
    @CollectionTable(
        name = "device_sensors_status",
        joinColumns = @JoinColumn(name = "device_id")

    )
    @MapKeyColumn(name = "sensor_name")
    @Column(name = "active")
    Map<String, Boolean> sensorStatus = new HashMap<>();


    @PrePersist
    private void generateDeviceId() {
        if (this.deviceId == null) {
            this.deviceId = UUID.randomUUID().toString();
        }
    }

    public void addCommandRecord(CommandRecord command) {
        this.commandRecords.add(command);
        command.setTargetDevice(this);
    }

    public void removeCommandRecord(CommandRecord command) {
        this.commandRecords.remove(command);
        command.setTargetDevice(null);
    }

    public boolean isWaitingCommand() {
        return status == DeviceStatus.COMMAND_PENDING;
    }

    public void startCommand() {
        this.status = DeviceStatus.COMMAND_PENDING;
    }

    public void startUpdate(FirmwareVersion target) {
        this.attemptedFirmwareVersion = target;
        this.status = DeviceStatus.COMMAND_PENDING;
    }

    public void commandFinished() {
        this.status = DeviceStatus.ACTIVE;
    }

    // WIFI_SET done: the device keeps this network as its backup
    public void wifiBackupSet(String ssid) {
        this.backupSsid = ssid;
    }

    // WIFI_SWITCH done: the backup became the primary and the old primary the backup
    public void wifiSwitched() {
        String previous = this.wifiSsid;
        this.wifiSsid = this.backupSsid;
        this.backupSsid = previous;
    }

    // The update did not happen: the device keeps running what it had
    public void updateAbandoned() {
        this.attemptedFirmwareVersion = null;
        this.status = DeviceStatus.ACTIVE;
    }

    // The update happened: the old version is kept for a rollback
    public void updatedTo(FirmwareVersion version) {
        this.previousFirmwareVersion = this.firmwareVersion;
        this.firmwareVersion = version;
        this.attemptedFirmwareVersion = null;
        this.status = DeviceStatus.ACTIVE;
        expectSensorsOf(version);
    }

    public void rolledBackTo(FirmwareVersion version) {
        this.firmwareVersion = version;
        this.previousFirmwareVersion = null;
    }

    // Reports a version the platform does not know
    public void runsUnknownVersion() {
        this.firmwareVersion = null;
    }

    // Sensors of a new version start inactive until the device reports them
    public void expectSensorsOf(FirmwareVersion version) {
        Map<String, Boolean> expected = new HashMap<>();
        for (FirmwareSensorConfig cfg : version.getSensorConfigs()) {
            expected.put(cfg.getSensor().getCode(), false);
        }
        this.sensorStatus = expected;
    }



    // Fields of the access projection as they were loaded; not persisted, not part of equality
    @jakarta.persistence.Transient
    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    private transient String accessFingerprintAtLoad;

    @Override
    public String accessFingerprint() {
        return name + "|" + chip + "|" + (firmwareVersion == null ? "" : firmwareVersion.getId());
    }

    @Override
    public void rememberAccessFingerprint() {
        accessFingerprintAtLoad = accessFingerprint();
    }

    @Override
    public boolean accessFingerprintChanged() {
        return !accessFingerprint().equals(accessFingerprintAtLoad);
    }
}
