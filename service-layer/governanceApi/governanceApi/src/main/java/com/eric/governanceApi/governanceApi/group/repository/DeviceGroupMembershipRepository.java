package com.eric.governanceApi.governanceApi.group.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroupMembership;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroupMembership.MembershipId;

public interface DeviceGroupMembershipRepository extends JpaRepository<DeviceGroupMembership, MembershipId> {

    List<DeviceGroupMembership> findByGroupId(Long groupId);

    // For the devices of a group: (device db id, number of groups it is in)
    @Query("""
        SELECT m.device.id, COUNT(m) FROM DeviceGroupMembership m
        WHERE m.device.id IN (SELECT g.device.id FROM DeviceGroupMembership g WHERE g.group.id = :groupId)
        GROUP BY m.device.id
        """)
    List<Object[]> countGroupsOfDevicesIn(@Param("groupId") Long groupId);

    // (group UUID, deviceId) of every membership
    @Query("SELECT m.group.groupId, m.device.deviceId FROM DeviceGroupMembership m")
    List<Object[]> findAllGroupDevicePairs();

    boolean existsByDeviceDeviceIdAndGroupGroupId(String deviceId, String groupId);

    Optional<DeviceGroupMembership> findByDeviceDeviceIdAndGroupGroupId(String deviceId, String groupId);

    @Query("""
        SELECT m.device FROM DeviceGroupMembership m
        WHERE m.group.id IN (
            SELECT a.id.groupId FROM UserGroupAssignment a
            WHERE a.id.keycloakUserId = :keycloakUserId
        )
        """)
    List<Device> findDevicesByKeycloakUserId(@Param("keycloakUserId") String keycloakUserId);

    @Query("""
        SELECT COUNT(m) FROM DeviceGroupMembership m
        WHERE m.device.deviceId = :deviceId
        AND m.id.groupId IN (
            SELECT a.id.groupId FROM UserGroupAssignment a
            WHERE a.id.keycloakUserId = :keycloakUserId
        )
        """)
    long countAccessibleByDeviceAndUser(@Param("deviceId") String deviceId,
                                        @Param("keycloakUserId") String keycloakUserId);

    List<DeviceGroupMembership> findByDeviceId(Long deviceId);

    void deleteByDeviceId(Long deviceId);
}
