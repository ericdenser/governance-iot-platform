package com.eric.governanceApi.governanceApi.hardware.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

import com.eric.governanceApi.governanceApi.hardware.domain.HardwareProfile;

public interface HardwareProfileRepository extends JpaRepository<HardwareProfile, String> {

    List<HardwareProfile> findAllByOrderByLabelAsc();
}
