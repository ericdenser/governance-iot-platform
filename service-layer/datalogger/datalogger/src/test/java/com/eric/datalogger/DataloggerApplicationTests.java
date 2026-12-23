package com.eric.datalogger;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;

// Starts the whole application: catches a bean that cannot be created
@SpringBootTest(properties = { "INFLUX_URL=http://localhost:1", "INFLUX_TOKEN=test" })
class DataloggerApplicationTests {

	private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

	static {
		REDIS.start();
	}

	@DynamicPropertySource
	static void redis(DynamicPropertyRegistry registry) {
		registry.add("REDIS_STREAMS_HOST", REDIS::getHost);
		registry.add("REDIS_STREAMS_PORT", () -> REDIS.getMappedPort(6379));
	}

	@Test
	void contextLoads() {
	}

}
