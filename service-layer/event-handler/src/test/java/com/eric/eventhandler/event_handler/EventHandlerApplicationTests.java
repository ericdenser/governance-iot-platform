package com.eric.eventhandler.event_handler;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

// Starts the whole application: catches a bean that cannot be created or a query that does not match the entities
@SpringBootTest(properties = "GOVAPI_URL=http://localhost:1")
class EventHandlerApplicationTests {

	private static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:15-alpine");
	private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

	static {
		DB.start();
		REDIS.start();
	}

	@DynamicPropertySource
	static void infrastructure(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", DB::getJdbcUrl);
		registry.add("POSTGRES_USER", DB::getUsername);
		registry.add("POSTGRES_PASSWORD", DB::getPassword);
		registry.add("REDIS_STREAMS_HOST", REDIS::getHost);
		registry.add("REDIS_STREAMS_PORT", () -> REDIS.getMappedPort(6379));
	}

	@Test
	void contextLoads() {
	}

}
