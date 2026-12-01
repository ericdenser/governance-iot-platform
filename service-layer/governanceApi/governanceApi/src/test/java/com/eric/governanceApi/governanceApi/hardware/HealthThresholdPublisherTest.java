package com.eric.governanceApi.governanceApi.hardware;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.eric.governanceApi.governanceApi.device.service.Devices;
import com.eric.governanceApi.governanceApi.hardware.domain.HardwareProfile;
import com.eric.governanceApi.governanceApi.hardware.service.HardwareProfiles;
import com.eric.governanceApi.governanceApi.live.service.HealthThresholdPublisher;
import com.eric.governanceApi.governanceApi.support.Build;

// Each device gets the temperature limit of its hardware profile, for the event-handler to judge health
class HealthThresholdPublisherTest {

    private final Devices devices = mock(Devices.class);
    private final HardwareProfiles profiles = mock(HardwareProfiles.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final HashOperations<String, Object, Object> hashes = mock(HashOperations.class);
    private final HealthThresholdPublisher publisher = new HealthThresholdPublisher(devices, profiles, redis);

    private static HardwareProfile profile(String code, double tempHighC) {
        HardwareProfile p = Build.profile(code);
        p.setTempHighC(tempHighC);
        return p;
    }

    @Test
    void everyDeviceGetsTheLimitOfItsHardwareAndTheMapIsSwappedAtOnce() {
        when(redis.opsForHash()).thenReturn(hashes);
        when(profiles.all()).thenReturn(List.of(profile("ESP32_S3", 70), profile("LINUX_ARM64", 85)));
        when(devices.hardwareById()).thenReturn(Map.of("d-esp", "ESP32_S3", "d-pi", "LINUX_ARM64", "d-ghost", "GONE"));

        publisher.publish();

        verify(hashes).putAll("health:temp_high_c:next", Map.of("d-esp", "70.0", "d-pi", "85.0"));
        verify(redis).rename("health:temp_high_c:next", "health:temp_high_c");
    }

    @Test
    void withoutDevicesTheMapIsRemoved() {
        when(profiles.all()).thenReturn(List.of(profile("ESP32_S3", 70)));
        when(devices.hardwareById()).thenReturn(Map.of());

        publisher.publish();

        verify(redis).delete("health:temp_high_c");
    }

    @Test
    void aRedisFailureIsLoggedNotThrown() {
        when(redis.opsForHash()).thenReturn(hashes);
        when(profiles.all()).thenReturn(List.of(profile("ESP32_S3", 70)));
        when(devices.hardwareById()).thenReturn(Map.of("d-esp", "ESP32_S3"));
        doThrow(new org.springframework.data.redis.RedisConnectionFailureException("down")).when(hashes).putAll(any(), any());

        publisher.publish();
    }
}
