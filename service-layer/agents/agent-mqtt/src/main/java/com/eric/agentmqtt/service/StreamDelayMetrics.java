package com.eric.agentmqtt.service;

import java.util.ArrayList;
import java.util.List;

import org.springframework.data.domain.Range;
import org.springframework.data.domain.Range.Bound;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.connection.stream.StreamInfo.XInfoGroup;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.MultiGauge.Row;
import io.micrometer.core.instrument.Tags;
import lombok.extern.slf4j.Slf4j;

// For each consumer group, how long its oldest unconfirmed message has been waiting; 0 = up to date
@Component
@Slf4j
public class StreamDelayMetrics {

    private static final List<String> STREAMS = List.of(
            RedisStreamPublisher.STREAM_TELEMETRY, RedisStreamPublisher.STREAM_STATUS, RedisStreamPublisher.STREAM_ERROR);

    private final StringRedisTemplate redis;
    private final MultiGauge delay;

    public StreamDelayMetrics(StringRedisTemplate redis, MeterRegistry registry) {
        this.redis = redis;
        this.delay = MultiGauge.builder("gov.stream.delay.seconds").register(registry);
    }

    @Scheduled(fixedDelayString = "${app.streams.delay-interval-ms:15000}")
    public void measure() {
        List<Row<?>> rows = new ArrayList<>();
        try {
            long now = System.currentTimeMillis();
            for (String stream : STREAMS) {
                if (!Boolean.TRUE.equals(redis.hasKey(stream))) continue;
                for (XInfoGroup g : redis.opsForStream().groups(stream)) {
                    rows.add(Row.of(Tags.of("stream", stream.substring(stream.indexOf(':') + 1), "group", g.groupName()),
                            delaySeconds(stream, g, now)));
                }
            }
        } catch (Exception e) {
            // Redis out has its own alert; no number is better than an old one
            log.debug("Atraso dos streams não medido: {}", e.getMessage());
            rows.clear();
        }
        delay.register(rows, true);
    }

    private double delaySeconds(String stream, XInfoGroup g, long now) {
        String oldest = null;
        if (g.pendingCount() > 0) {
            oldest = redis.opsForStream().pending(stream, g.groupName()).minMessageId();
        } else {
            var next = redis.opsForStream().range(stream, Range.rightUnbounded(Bound.exclusive(g.lastDeliveredId())),
                    Limit.limit().count(1));
            if (next != null && !next.isEmpty()) oldest = next.get(0).getId().getValue();
        }
        return oldest == null ? 0 : Math.max(0, now - Long.parseLong(oldest.split("-")[0])) / 1000.0;
    }
}
