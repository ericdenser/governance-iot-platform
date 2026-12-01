package com.eric.eventhandler.event_handler.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

// The temperature limit comes from the device's hardware profile when the govApi published one
class HealthEvaluatorTest {

    private final HealthEvaluator evaluator = new HealthEvaluator();

    HealthEvaluatorTest() {
        ReflectionTestUtils.setField(evaluator, "batteryLowMv", 3500.0);
        ReflectionTestUtils.setField(evaluator, "batteryHysteresisMv", 100.0);
        ReflectionTestUtils.setField(evaluator, "tempHighC", 70.0);
        ReflectionTestUtils.setField(evaluator, "tempHysteresisC", 5.0);
    }

    @Test
    void withoutAPublishedLimitTheConfiguredOneApplies() {
        assertEquals(Set.of(HealthEvaluator.HIGH_TEMP), evaluator.evaluate(Set.of(), null, 72.0, null));
    }

    @Test
    void aPcWithAHigherLimitStaysHealthyAtTheSameTemperature() {
        assertTrue(evaluator.evaluate(Set.of(), null, 72.0, 85.0).isEmpty());
        assertEquals(Set.of(HealthEvaluator.HIGH_TEMP), evaluator.evaluate(Set.of(), null, 86.0, 85.0));
    }

    @Test
    void theHysteresisFollowsTheDeviceLimit() {
        Set<String> hot = Set.of(HealthEvaluator.HIGH_TEMP);
        assertEquals(hot, evaluator.evaluate(hot, null, 82.0, 85.0));
        assertTrue(evaluator.evaluate(hot, null, 80.0, 85.0).isEmpty());
    }
}
