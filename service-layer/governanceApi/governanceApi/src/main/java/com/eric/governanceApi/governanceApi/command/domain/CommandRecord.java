package com.eric.governanceApi.governanceApi.command.domain;

import org.slf4j.event.Level;
import com.eric.governanceApi.governanceApi.shared.web.LogContext;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.shared.persistence.AuthoredEntity;
import com.eric.governanceApi.governanceApi.shared.web.RequestTrace;

import java.time.Duration;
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
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Getter
@Setter
@NoArgsConstructor
@Entity
public class CommandRecord extends AuthoredEntity {
    
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "command_id", unique = true, nullable = false, updatable = false)
    private String commandId;

    // O Enum do comando enviado (ex: REBOOT, DEEP_SLEEP, UPDATE)
    @Enumerated(EnumType.STRING)
    @Column(name = "command_type", nullable = false)
    private DeviceCommands commandType;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private CommandStatus status = CommandStatus.PENDING;

    // Data de envio
    @Column(name = "sent_at", nullable = false)
    private Instant sentAt = Instant.now();

    @Column(name = "payload", columnDefinition = "TEXT")
    private String payload;

    // UUID da versão especifica do firmware alvo para comandos UPDATE; null para outros tipos
    @Column(name = "target_version_id", length = 36)
    private String targetVersionId;

    // Data em que o ESP32 confirmou a execução (pode ser null se ainda estiver pendente)
    @Column(name = "completed_at")
    private Instant completedAt;

    @Column(name = "error_message", columnDefinition = "TEXT")
    private String errorMessage;

    // Id of the request that asked for it: ties the device's answer to who sent the command
    @Column(name = "trace", length = 64)
    private String trace;

    @JoinColumn(name = "event_id", nullable = false)
    @ManyToOne(fetch = FetchType.LAZY)
    private Device targetDevice;

    // Nullable: records anteriores ao agrupamento não têm batch
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "batch_id")
    private CommandBatch batch;


    public void complete(Instant at) {
        this.status = CommandStatus.COMPLETED_SUCCESS;
        this.completedAt = at;
        logEnd(Level.INFO, "concluído");
    }

    public void fail(Instant at, String reason) {
        this.status = CommandStatus.FAILED;
        this.completedAt = at;
        this.errorMessage = reason;
        logEnd(Level.WARN, "falhou");
    }

    public void timeOut(Instant at, String reason) {
        this.status = CommandStatus.TIMEOUT;
        this.completedAt = at;
        this.errorMessage = reason;
        logEnd(Level.WARN, "sem resposta");
    }

    // "pedido" is the trace of the request that sent it: the device answers with another one
    private void logEnd(Level level, String how) {
        try (var context = LogContext.of(targetDevice != null ? targetDevice.getDeviceId() : null, commandType.name())) {
            log.atLevel(level).log("Comando {} {} em {}s (pedido={}){}", commandType, how,
                    Duration.between(sentAt, Instant.now()).toSeconds(), trace != null ? trace : "-",
                    errorMessage != null ? ": " + errorMessage : "");
        }
    }

    @PrePersist
    private void generadeCommandID() {
        if (this.commandId == null) {
            this.commandId = UUID.randomUUID().toString();
        }
        if (this.trace == null) this.trace = RequestTrace.current();
    }

}
