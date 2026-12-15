package com.eric.governanceApi.governanceApi.shared.stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.stream.StreamMessageListenerContainer;
import org.springframework.data.redis.stream.Subscription;
import org.testcontainers.containers.GenericContainer;

// A Redis outage must not end the subscription: the consumer has to resume reading when Redis is back
class StreamSubscriptionsTest {

    private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate redis;

    @BeforeAll
    static void start() {
        REDIS.start();
        factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)),
                LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(1)).build());
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
    }

    @AfterAll
    static void stop() {
        factory.destroy();
        REDIS.stop();
    }

    @Test
    void keepsReadingAfterRedisStopsAnswering() throws Exception {
        redis.opsForStream().createGroup("s", ReadOffset.from("0"), "g");
        var received = new LinkedBlockingQueue<String>();
        var container = StreamMessageListenerContainer.create(factory,
                StreamMessageListenerContainer.StreamMessageListenerContainerOptions.builder()
                        .pollTimeout(Duration.ofMillis(500)).build());
        Subscription sub = StreamSubscriptions.subscribe(container, "s", "g", "c",
                (MapRecord<String, String, String> r) -> received.add(r.getValue().get("n")));
        container.start();
        try {
            redis.opsForStream().add("s", Map.of("n", "1"));
            assertEquals("1", received.poll(10, TimeUnit.SECONDS));

            // Redis down long enough for the blocked XREADGROUP to time out
            var docker = REDIS.getDockerClient();
            docker.pauseContainerCmd(REDIS.getContainerId()).exec();
            Thread.sleep(4000);
            docker.unpauseContainerCmd(REDIS.getContainerId()).exec();

            redis.opsForStream().add("s", Map.of("n", "2"));
            assertEquals("2", received.poll(15, TimeUnit.SECONDS));
            assertTrue(sub.isActive());
        } finally {
            container.stop();
        }
    }
}
