package com.eric.governanceApi.governanceApi.group.repository;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.eric.governanceApi.governanceApi.group.domain.DeviceGroup;

public interface DeviceGroupRepository extends JpaRepository<DeviceGroup, Long> {
    Optional<DeviceGroup> findByGroupId(String groupId);
    boolean existsByName(String name);
}
