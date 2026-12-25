package com.eric.governanceApi.governanceApi.live.service;

import java.util.HashMap;
import java.util.Map;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.NestedRuntimeException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.eric.governanceApi.governanceApi.device.service.Devices;
import com.eric.governanceApi.governanceApi.hardware.domain.HardwareProfile;
import com.eric.governanceApi.governanceApi.hardware.service.HardwareProfiles;
import com.eric.governanceApi.governanceApi.hardware.service.HardwareProfilesChanged;

import lombok.extern.slf4j.Slf4j;

// The event-handler judges device health but does not know hardware: it reads each device's limit from here
@Slf4j
@Component
public class HealthThresholdPublisher {

    public static final String TEMP_HIGH_KEY = "health:temp_high_c";
    private static final String TEMP_HIGH_TMP = TEMP_HIGH_KEY + ":next";

    private final Devices devices;
    private final HardwareProfiles hardwareProfiles;
    private final StringRedisTemplate redis;

    public HealthThresholdPublisher(Devices devices, HardwareProfiles hardwareProfiles, StringRedisTemplate redis) {
        this.devices = devices;
        this.hardwareProfiles = hardwareProfiles;
        this.redis = redis;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        publish();
    }

    // Also covers devices registered since the last run
    @Scheduled(initialDelay = 300_000, fixedDelayString = "${app.health.threshold-sync-ms:300000}")
    public void periodic() {
        publish();
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onProfilesChanged(HardwareProfilesChanged event) {
        publish();
    }

    // Written aside and renamed: readers never see a half-built map, and deleted devices drop out
    public void publish() {
        try {
            Map<String, Double> limitByCode = new HashMap<>();
            for (HardwareProfile p : hardwareProfiles.all()) limitByCode.put(p.getCode(), p.getTempHighC());

            Map<String, String> limits = new HashMap<>();
            devices.hardwareById().forEach((deviceId, code) -> {
                Double limit = limitByCode.get(code);
                if (limit != null) limits.put(deviceId, String.valueOf(limit));
            });

            if (limits.isEmpty()) {
                redis.delete(TEMP_HIGH_KEY);
                return;
            }
            redis.delete(TEMP_HIGH_TMP);
            redis.opsForHash().putAll(TEMP_HIGH_TMP, limits);
            redis.rename(TEMP_HIGH_TMP, TEMP_HIGH_KEY);
            log.debug("Health thresholds published for {} device(s)", limits.size());
        } catch (RuntimeException e) {
            // an outage is one line; anything else is a bug and keeps its stack trace
            log.warn("Limites de temperatura não publicados no Redis: {}", e.getMessage(),
                    e instanceof NestedRuntimeException ? null : e);
        }
    }
}
