package com.eric.governanceApi.governanceApi.error.domain;

import jakarta.persistence.PostPersist;
import lombok.extern.slf4j.Slf4j;
import com.eric.governanceApi.governanceApi.device.domain.Device;

import java.time.Instant;
import java.util.UUID;


import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PrePersist;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@Slf4j
@Entity
public class ErrorRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "error_id", unique = true, nullable = false, updatable = false, length = 36)
    private String errorId;

    @Enumerated(EnumType.STRING)
    @Column(name = "error_name", nullable = false)
    private DeviceError error;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private ErrorStatus status = ErrorStatus.PENDING;

    // Data de envio
    @Column(name = "sent_at", nullable = false)
    private Instant reportedAt = Instant.now();

    @Column(name = "message", columnDefinition = "TEXT")
    private String message;

    // Data em que o ESP32 confirmou a execução (pode ser null se ainda estiver pendente)
    @Column(name = "completed_at")
    private Instant fixedAt;

    @Column(name = "error_details", length = 500)
    private String details;

    @JoinColumn(name = "device_id", nullable = false)
    @ManyToOne(fetch = FetchType.LAZY)
    private Device device;

    // One line per error a device reports, whatever the handler does with it
    @PostPersist
    private void logReport() {
        if (status == ErrorStatus.FIXED) log.info("Erro do device {} já resolvido: {}", error, message);
        else log.warn("Erro do device {}: {}{}", error, message, details != null ? " " + details : "");
    }

    // The firmware does not limit this field, the column holds 500
    public void setDetails(String details) {
        this.details = details != null && details.length() > 500 ? details.substring(0, 500) : details;
    }

    @PrePersist
    private void generateErrorId() {
        if (this.errorId == null) {
            this.errorId = UUID.randomUUID().toString();
        }
    }
}
