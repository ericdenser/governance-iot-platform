package com.eric.eventhandler.event_handler.repository;

import java.time.Instant;
import java.util.List;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import com.eric.eventhandler.event_handler.enums.EventDeliveryStatus;
import com.eric.eventhandler.event_handler.enums.EventType;
import com.eric.eventhandler.event_handler.model.entity.EventLog;

public interface EventLogRepository extends JpaRepository<EventLog, Long> {

    List<EventLog> findByDeviceIdOrderByTimestampDesc(String device_id);

    List<EventLog> findByEventTypeOrderByTimestampDesc(EventType eventType);

    List<EventLog> findTop50ByOrderByTimestampDesc();

    boolean existsBySourceMessageId(String sourceMessageId);

    boolean existsByDeviceIdAndWebhookUrlAndDeliveryStatusIn(
        String deviceId, String webhookUrl, List<EventDeliveryStatus> statuses);

    // Retorna o evento mais antigo pendente/falhado por device+webhook (fila FIFO); QUEUED nunca tentado tem lastAttemptAt nulo.
    @Query("""
        SELECT e FROM EventLog e
         WHERE e.deliveryStatus IN :statuses
           AND (e.lastAttemptAt IS NULL OR e.lastAttemptAt < :readyBefore)
           AND NOT EXISTS (SELECT 1 FROM EventLog older
                             WHERE older.deviceId = e.deviceId
                               AND older.webhookUrl = e.webhookUrl
                               AND older.deliveryStatus IN :statuses
                               AND older.timestamp < e.timestamp)
         ORDER BY e.timestamp ASC
        """)
    List<EventLog> findRetryable(
        @Param("statuses") List<EventDeliveryStatus> statuses,
        @Param("readyBefore") Instant readyBefore,
        Pageable pageable);

    // Deliveries cut by a restart: nobody is sending them any more, so they go to the retry queue
    @Modifying
    @Transactional
    @Query("""
        UPDATE EventLog e SET e.deliveryStatus = com.eric.eventhandler.event_handler.enums.EventDeliveryStatus.FAILED
         WHERE e.deliveryStatus = com.eric.eventhandler.event_handler.enums.EventDeliveryStatus.PENDING
           AND e.timestamp < :startedAt
        """)
    int releaseInterrupted(@Param("startedAt") Instant startedAt);

    long countByDeliveryStatusIn(List<EventDeliveryStatus> statuses);

    @Query("SELECT MIN(e.timestamp) FROM EventLog e WHERE e.deliveryStatus IN :statuses")
    Instant oldestIn(@Param("statuses") List<EventDeliveryStatus> statuses);
}
