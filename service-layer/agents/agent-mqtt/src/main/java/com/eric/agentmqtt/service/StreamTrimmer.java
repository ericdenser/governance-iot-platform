package com.eric.agentmqtt.service;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.stream.PendingMessagesSummary;
import org.springframework.data.redis.connection.stream.StreamInfo.XInfoGroup;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

// Trims each stream up to what every consumer group acknowledged; XADD's MAXLEN is only a memory backstop
@Component
@Slf4j
public class StreamTrimmer {

    private static final List<String> STREAMS = List.of(
            RedisStreamPublisher.STREAM_TELEMETRY, RedisStreamPublisher.STREAM_STATUS, RedisStreamPublisher.STREAM_ERROR);

    private final StringRedisTemplate redis;
    private final long keepMs;

    public StreamTrimmer(StringRedisTemplate redis, @Value("${app.streams.keep-ms:120000}") long keepMs) {
        this.redis = redis;
        this.keepMs = keepMs;
    }

    @Scheduled(fixedDelayString = "${app.streams.trim-interval-ms:30000}", initialDelay = 30000)
    public void trimAll() {
        long now = System.currentTimeMillis();
        for (String stream : STREAMS) {
            try {
                trim(stream, now);
            } catch (Exception e) {
                log.warn("Limpeza de {} falhou: {}", stream, e.getMessage());
            }
        }
    }

    long trim(String stream, long nowMs) {
        if (!Boolean.TRUE.equals(redis.hasKey(stream))) return 0;
        var groups = redis.opsForStream().groups(stream);
        if (groups.isEmpty()) return 0;

        // the tail stays for live readers resuming by id (data-access)
        long[] threshold = {nowMs - keepMs, 0};
        for (XInfoGroup g : groups) {
            String keepFrom = g.lastDeliveredId();
            if (g.pendingCount() > 0) {
                PendingMessagesSummary p = redis.opsForStream().pending(stream, g.groupName());
                keepFrom = p.minMessageId();
            }
            long[] id = parse(keepFrom);
            if (compare(id, threshold) < 0) threshold = id;
        }
        String minId = threshold[0] + "-" + threshold[1];
        Long removed = redis.execute((RedisCallback<Long>) c -> (Long) c.execute("XTRIM",
                bytes(stream), bytes("MINID"), bytes(minId)));

        Long size = redis.opsForStream().size(stream);
        if (size != null && size > RedisStreamPublisher.MAX_ENTRIES * 8 / 10) {
            log.warn("{} com {} entradas (limite {}): consumidores atrasados, perto de perder dados",
                    stream, size, RedisStreamPublisher.MAX_ENTRIES);
        }
        return removed == null ? 0 : removed;
    }

    private static long[] parse(String id) {
        int dash = id.indexOf('-');
        if (dash < 0) return new long[]{Long.parseLong(id), 0};
        return new long[]{Long.parseLong(id.substring(0, dash)), Long.parseLong(id.substring(dash + 1))};
    }

    private static int compare(long[] a, long[] b) {
        return a[0] != b[0] ? Long.compare(a[0], b[0]) : Long.compare(a[1], b[1]);
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
