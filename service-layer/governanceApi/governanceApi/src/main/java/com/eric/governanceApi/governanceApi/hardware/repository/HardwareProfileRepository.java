package com.eric.governanceApi.governanceApi.hardware.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.eric.governanceApi.governanceApi.hardware.domain.HardwareProfile;

public interface HardwareProfileRepository extends JpaRepository<HardwareProfile, String> {

    List<HardwareProfile> findAllByOrderByLabelAsc();

    // Devices plus firmwares that point to this profile
    @Query(value = """
        SELECT (SELECT count(*) FROM devices WHERE chip = :code)
             + (SELECT count(*) FROM firmwares WHERE target_chip = :code)
        """, nativeQuery = true)
    long countUsage(@Param("code") String code);
}
