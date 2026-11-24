package com.eric.governanceApi.governanceApi.sensor.dto;

import com.eric.governanceApi.governanceApi.sensor.domain.Sensor;

public record SensorResponseDTO(
    String sensorId,
    String code,
    String name,
    String createdByActorId,
    String createdByUsername
) {

    public static SensorResponseDTO from(Sensor sensor) {
        return new SensorResponseDTO(
            sensor.getSensorId(),
            sensor.getCode(),
            sensor.getName(),
            sensor.getCreatedByActorId(),
            sensor.getCreatedByUsername()
        );
    }
}
