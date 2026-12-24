package com.eric.governanceApi.governanceApi.command.repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.command.domain.CommandStatus;
import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;

public interface CommandRecordRepository extends JpaRepository<CommandRecord, Long> {

    List<CommandRecord> findByStatusAndSentAtBefore(CommandStatus status, Instant threshold);

    List<CommandRecord> findByStatus(CommandStatus status);

    Page<CommandRecord> findByTargetDevice_DeviceId(String deviceId, Pageable pageable);

    Optional<CommandRecord> findFirstByTargetDevice_DeviceIdAndStatus(String deviceId, CommandStatus status);

    Optional<CommandRecord> findFirstByTargetDevice_DeviceIdAndStatusAndCommandType(String deviceId, CommandStatus status, DeviceCommands commandType);

    // with the firmware, which decides the timeout
    @Query("""
        SELECT c FROM CommandRecord c JOIN FETCH c.targetDevice d LEFT JOIN FETCH d.firmwareVersion
        WHERE c.status = :status AND d.deviceId IN :deviceIds
        """)
    List<CommandRecord> findByDevicesAndStatus(@Param("deviceIds") Collection<String> deviceIds,
                                               @Param("status") CommandStatus status);

    List<CommandRecord> findByBatch_BatchIdOrderByIdAsc(String batchId);

    // Records do batch restritos aos devices dos grupos do usuário
    @Query("""
        SELECT c FROM CommandRecord c
        WHERE c.batch.batchId = :batchId
        AND c.targetDevice.id IN (
            SELECT m.id.deviceId FROM DeviceGroupMembership m
            WHERE m.id.groupId IN (
                SELECT a.id.groupId FROM UserGroupAssignment a
                WHERE a.id.keycloakUserId = :keycloakUserId
            )
        )
        ORDER BY c.id ASC
        """)
    List<CommandRecord> findByBatchIdVisibleTo(@Param("batchId") String batchId,
                                              @Param("keycloakUserId") String keycloakUserId);

    interface BatchStatusCount {
        Long getBatchId();
        CommandStatus getStatus();
        Long getTotal();
    }

    @Query("""
        SELECT c.batch.id AS batchId, c.status AS status, COUNT(c) AS total
        FROM CommandRecord c
        WHERE c.batch.id IN :batchIds
        GROUP BY c.batch.id, c.status
        """)
    List<BatchStatusCount> countStatusesByBatchIds(@Param("batchIds") List<Long> batchIds);

    @Modifying
    @Query("DELETE FROM CommandRecord e WHERE e.targetDevice.id = :deviceId")
    void deleteByDeviceId(@Param("deviceId") Long deviceId);
}
