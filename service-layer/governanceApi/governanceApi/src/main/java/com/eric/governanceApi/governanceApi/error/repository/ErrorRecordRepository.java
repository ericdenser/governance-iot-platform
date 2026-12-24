package com.eric.governanceApi.governanceApi.error.repository;

import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;


import com.eric.governanceApi.governanceApi.error.domain.DeviceError;
import com.eric.governanceApi.governanceApi.error.domain.ErrorStatus;
import com.eric.governanceApi.governanceApi.error.domain.ErrorRecord;

public interface ErrorRecordRepository extends JpaRepository<ErrorRecord, Long>, JpaSpecificationExecutor<ErrorRecord> {

    @Query("SELECT e FROM ErrorRecord e WHERE e.device.deviceId = :deviceId AND e.error = :error AND e.status = :status ORDER BY e.reportedAt DESC LIMIT 1")
    Optional<ErrorRecord> findLatestByDeviceAndErrorAndStatus(
        @Param("deviceId") String deviceId,
        @Param("error") DeviceError error,
        @Param("status") ErrorStatus status
    );

    List<ErrorRecord> findByDevice_DeviceIdAndErrorAndStatus(String deviceId, DeviceError error, ErrorStatus status);

    Optional<ErrorRecord> findFirstByDevice_DeviceIdAndErrorOrderByReportedAtDesc(
        String deviceId,
        DeviceError error
    );

    Page<ErrorRecord> findByDevice_DeviceId(String deviceId, Pageable pageable);

    Page<ErrorRecord> findAllByOrderByReportedAtDesc(Pageable pageable);

    @Query("""
        SELECT e FROM ErrorRecord e
        WHERE e.device.id IN (
            SELECT m.id.deviceId FROM DeviceGroupMembership m
            WHERE m.id.groupId IN (
                SELECT a.id.groupId FROM UserGroupAssignment a
                WHERE a.id.keycloakUserId = :keycloakUserId
            )
        )
        """)
    Page<ErrorRecord> findAllByKeycloakUserId(@Param("keycloakUserId") String keycloakUserId, Pageable pageable);

    @Modifying
    @Query("DELETE FROM ErrorRecord e WHERE e.device.id = :deviceId")
    void deleteByDeviceId(@Param("deviceId") Long deviceId);
}
