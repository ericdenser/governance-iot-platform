package com.eric.governanceApi.governanceApi.sensor.service;

import java.util.Optional;

import org.springframework.stereotype.Component;

import com.eric.governanceApi.governanceApi.sensor.domain.Sensor;
import com.eric.governanceApi.governanceApi.sensor.repository.SensorRepository;

// What other modules may ask about the sensor catalog
@Component
public class Sensors {

    private final SensorRepository repository;

    public Sensors(SensorRepository repository) {
        this.repository = repository;
    }

    public Optional<Sensor> find(String sensorId) {
        return repository.findBySensorId(sensorId);
    }
}
