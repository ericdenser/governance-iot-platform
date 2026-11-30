package com.eric.governanceApi.governanceApi.hardware.service;

import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.eric.governanceApi.governanceApi.hardware.domain.HardwareProfile;
import com.eric.governanceApi.governanceApi.hardware.repository.HardwareProfileRepository;

import lombok.RequiredArgsConstructor;

// Entry point other modules use to read hardware profiles
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class HardwareProfiles {

    // Requests from before the hardware field existed are ESP32-S3
    public static final String DEFAULT_CODE = "ESP32_S3";

    private final HardwareProfileRepository repository;

    public Optional<HardwareProfile> find(String code) {
        return code == null ? Optional.empty() : repository.findById(code);
    }

    // For records that already exist: any profile, active or not
    public HardwareProfile require(String code) {
        return find(code).orElseThrow(() -> new IllegalArgumentException("Hardware desconhecido: " + code));
    }

    // For something new (device, firmware, package): null means the default, inactive ones are refused
    public HardwareProfile forNew(String code) {
        HardwareProfile profile = require(code == null || code.isBlank() ? DEFAULT_CODE : code);
        if (!profile.isActive()) {
            throw new IllegalArgumentException("Hardware " + profile.getCode() + " está desativado.");
        }
        return profile;
    }

    public List<HardwareProfile> all() {
        return repository.findAllByOrderByLabelAsc();
    }
}
