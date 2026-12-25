package com.eric.dataaccess.live;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.NestedRuntimeException;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.stream.StreamMessageListenerContainer;
import org.springframework.data.redis.stream.StreamMessageListenerContainer.StreamMessageListenerContainerOptions;
import org.springframework.stereotype.Component;

import com.eric.dataaccess.scope.AccessScope;
import com.eric.dataaccess.scope.NotFoundException;
import com.eric.dataaccess.web.DataAccessLimits;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import tools.jackson.databind.json.JsonMapper;

// One reader of stream:telemetry and one subscription to channel:device-live per instance, fanned out by scope
@Component
public class LiveHub {

    public static final String STREAM = "stream:telemetry";
    public static final String CHANNEL = "channel:device-live";
    public static final String HEARTBEAT = "heartbeat";
    private static final Logger log = LoggerFactory.getLogger(LiveHub.class);

    private final StringRedisTemplate redis;
    private final AccessScope scope;
    private final JsonMapper json;
    private final DataAccessLimits limits;
    private final Set<LiveSubscriber> subscribers = new CopyOnWriteArraySet<>();
    // resume replays read the shared stream in pages; a few at a time keeps memory and Redis load bounded after a restart
    private static final int REPLAY_PAGE = 500;
    private final java.util.concurrent.Semaphore replays = new java.util.concurrent.Semaphore(4, true);

    private StreamMessageListenerContainer<String, MapRecord<String, String, String>> streamReader;
    private RedisMessageListenerContainer channelReader;
    private LettuceConnectionFactory blockingFactory;
    private ScheduledExecutorService scopeTimer;
    private volatile String seenVersion;

    private int readFailures;
    private long lastReadFailure;

    public LiveHub(StringRedisTemplate redis, AccessScope scope, JsonMapper json, DataAccessLimits limits) {
        this.redis = redis;
        this.scope = scope;
        this.json = json;
        this.limits = limits;
    }

    // One failure is the service stopping or a hiccup; from the third in a row on Redis is down
    private synchronized void readFailed(Throwable e) {
        long now = System.currentTimeMillis();
        if (now - lastReadFailure > 90_000) readFailures = 0;
        lastReadFailure = now;
        int n = ++readFailures;
        if (n == 1) log.info("Tempo real: leitura do Redis interrompida, tentando de novo: {}", e.getMessage());
        if (n % 30 == 3) log.error("Tempo real parado, Redis fora do ar: {}", e.getMessage());
    }

    @PostConstruct
    public synchronized void start() {
        if (streamReader != null) return;
        var options = StreamMessageListenerContainerOptions.builder()
                .pollTimeout(Duration.ofSeconds(2)).batchSize(500)
                .errorHandler(this::readFailed)
                .build();
        // XREAD BLOCK must not run on the shared connection, or every other Redis call waits behind it
        blockingFactory = dedicatedFactory();
        streamReader = StreamMessageListenerContainer.create(blockingFactory != null ? blockingFactory : redis.getConnectionFactory(), options);
        String start = lastStreamId();
        // keep reading after errors (Redis restart, timeout); the container resumes from the last id it saw
        var request = StreamMessageListenerContainer.StreamReadRequest
                .builder(StreamOffset.create(STREAM, start == null ? ReadOffset.latest() : ReadOffset.from(start)))
                .cancelOnError(t -> false)
                .errorHandler(this::readFailed)
                .build();
        streamReader.register(request, this::onTelemetry);
        streamReader.start();

        channelReader = new RedisMessageListenerContainer();
        channelReader.setConnectionFactory(redis.getConnectionFactory());
        channelReader.addMessageListener((Message m, byte[] p) -> onDevice(new String(m.getBody())), new ChannelTopic(CHANNEL));
        channelReader.afterPropertiesSet();
        channelReader.start();

        seenVersion = safeVersion();
        long every = limits.stream().scopeCheck().toMillis();
        scopeTimer = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("live-scope").factory());
        scopeTimer.scheduleWithFixedDelay(this::refreshScopes, every, every, TimeUnit.MILLISECONDS);
        long beat = limits.stream().heartbeat().toMillis();
        scopeTimer.scheduleWithFixedDelay(this::heartbeat, beat, beat, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    public synchronized void stop() {
        if (scopeTimer != null) scopeTimer.shutdownNow();
        if (streamReader != null) streamReader.stop();
        if (channelReader != null) {
            channelReader.stop();
            try {
                channelReader.destroy();
            } catch (Exception ignored) {
                // shutting down
            }
        }
        subscribers.forEach(s -> s.close("shutdown"));
        if (blockingFactory != null) blockingFactory.destroy();
        streamReader = null;
    }

    public void connect(LiveSubscriber s) {
        connect(s, null);
    }

    // Resolves the scope (404 if empty or if the filter reaches outside it), then replays and goes live on the subscriber's thread
    public void connect(LiveSubscriber s, String lastEventId) {
        if (lastEventId != null && !StreamIds.valid(lastEventId)) throw new IllegalArgumentException("Last-Event-ID inválido");
        Set<String> allowed = resolve(s);
        // nothing to see (no group, revoked client with a still valid token): refuse instead of holding an idle slot
        if (allowed.isEmpty()) throw new NotFoundException();
        s.allow(allowed);
        s.attach(() -> subscribers.remove(s));
        // registered first: live entries queue up while the replay runs and those already replayed are dropped by id
        subscribers.add(s);
        String tail = lastEventId == null ? null : lastStreamId();
        s.start(lastEventId == null ? null : () -> replay(s, lastEventId, tail));
    }

    private void replay(LiveSubscriber s, String lastEventId, String tail) throws Exception {
        replays.acquire();
        try {
            var first = redis.opsForStream().range(STREAM, org.springframework.data.domain.Range.unbounded(),
                    org.springframework.data.redis.connection.Limit.limit().count(1));
            if (first != null && !first.isEmpty() && StreamIds.compare(lastEventId, first.get(0).getId().getValue()) < 0) {
                s.send(gap(lastEventId, first.get(0).getId().getValue()));
            }
            if (tail == null || StreamIds.compare(lastEventId, tail) >= 0) return;

            int max = limits.stream().resumeMax();
            int scanned = 0;
            String cursor = lastEventId;
            // pages up to the tail seen at connect time; only the caller's devices are parsed and sent
            while (scanned < max) {
                int want = Math.min(REPLAY_PAGE, max - scanned);
                var page = redis.opsForStream().range(STREAM,
                        org.springframework.data.domain.Range.of(org.springframework.data.domain.Range.Bound.exclusive(cursor),
                                org.springframework.data.domain.Range.Bound.inclusive(tail)),
                        org.springframework.data.redis.connection.Limit.limit().count(want));
                if (page == null || page.isEmpty()) break;
                for (var r : page) {
                    cursor = r.getId().getValue();
                    scanned++;
                    Object device = r.getValue().get("deviceId");
                    if (device != null && s.sees(device.toString())) {
                        LiveEvent e = telemetryEvent(cursor, r.getValue());
                        if (e != null) s.send(e);
                    }
                }
                if (page.size() < want) break;
            }
            s.skipUpTo(tail);
            // more was missed than the replay window: the client fills (cursor, tail] through /telemetry
            if (StreamIds.compare(cursor, tail) < 0) s.send(gap(cursor, tail));
        } finally {
            replays.release();
        }
    }

    private static LiveEvent gap(String from, String resumedAt) {
        return new LiveEvent("gap", null, null, Map.of("lastEventId", from, "resumedAt", resumedAt));
    }

    public int connections() {
        return subscribers.size();
    }

    // Throws NotFoundException when the filter reaches outside the caller's scope
    public void check(com.eric.dataaccess.security.Caller caller, Set<String> devices, String group) {
        resolve(caller, devices, group);
    }

    private Set<String> resolve(LiveSubscriber s) {
        return resolve(s.caller(), s.requestedDevices(), s.requestedGroup());
    }

    private Set<String> resolve(com.eric.dataaccess.security.Caller caller, Set<String> devices, String group) {
        Set<String> out = new HashSet<>(group == null ? scope.visibleDevices(caller) : scope.devicesOfGroup(caller, group));
        if (!devices.isEmpty()) {
            scope.requireDevices(caller, devices);
            out.retainAll(devices);
            if (out.isEmpty()) throw new NotFoundException();
        }
        return out;
    }

    // Goes through each connection's queue, so it is sent by the same thread as the events
    private void heartbeat() {
        LiveEvent beat = new LiveEvent(HEARTBEAT, null, null, null);
        subscribers.forEach(s -> s.offer(beat));
    }

    // Projection changed: every connection gets its new scope; one that lost everything is closed.
    // The version is only marked as seen when every connection was updated, so a failure is retried next tick.
    void refreshScopes() {
        String version;
        try {
            version = scope.version();
        } catch (RuntimeException e) {
            // an outage is one line; anything else is a bug and keeps its stack trace
            log.warn("Tempo real: acesso dos conectados não foi conferido: {}", e.getMessage(), e instanceof NestedRuntimeException ? null : e);
            return;
        }
        if (version.equals(seenVersion)) return;
        boolean complete = true;
        for (LiveSubscriber s : subscribers) {
            try {
                Set<String> now;
                try {
                    now = resolve(s);
                } catch (NotFoundException e) {
                    now = Set.of();
                }
                if (now.isEmpty()) s.close("revoked");
                else s.allow(now);
            } catch (RuntimeException e) {
                complete = false;
                log.warn("Tempo real: acesso de {} não foi conferido: {}", s.caller().sub(), e.getMessage(), e instanceof NestedRuntimeException ? null : e);
            }
        }
        if (complete) seenVersion = version;
    }

    private LettuceConnectionFactory dedicatedFactory() {
        if (!(redis.getConnectionFactory() instanceof LettuceConnectionFactory shared)) return null;
        LettuceConnectionFactory f = new LettuceConnectionFactory(shared.getStandaloneConfiguration(), shared.getClientConfiguration());
        f.setShareNativeConnection(false);
        f.afterPropertiesSet();
        f.start();
        return f;
    }

    // Newest entry id ("0-0" for an empty stream); null when Redis cannot be read (the reader then starts at "$")
    private String lastStreamId() {
        try {
            var last = redis.opsForStream().reverseRange(STREAM, org.springframework.data.domain.Range.unbounded(),
                    org.springframework.data.redis.connection.Limit.limit().count(1));
            return last == null || last.isEmpty() ? "0-0" : last.get(0).getId().getValue();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private String safeVersion() {
        try {
            return scope.version();
        } catch (RuntimeException e) {
            return "";
        }
    }

    void onTelemetry(MapRecord<String, String, String> record) {
        LiveEvent e = telemetryEvent(record.getId().getValue(), record.getValue());
        if (e != null) dispatch(e);
    }

    private LiveEvent telemetryEvent(String id, Map<?, ?> v) {
        Object deviceId = v.get("deviceId");
        if (deviceId == null) return null;
        Map<String, Object> data = new LinkedHashMap<>();
        Map<?, ?> payload = payload(str(v.get("payload")));
        String received = time(str(v.get("timestamp")));
        // time = when the device read it (12:40 stays 12:40 even if it arrives at 13:00); receivedAt = arrival
        String measured = readingTime(payload.get("deviceTimestamp"));
        data.put("deviceId", deviceId.toString());
        data.put("time", measured != null ? measured : received);
        data.put("receivedAt", received);
        if ("server".equals(payload.get("timeSource"))) data.put("timeSource", "server");
        Object readings = payload.get("readings");
        data.put("readings", readings == null ? Map.of() : readings);
        return new LiveEvent("telemetry", id, deviceId.toString(), data);
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }

    private void onDevice(String payload) {
        try {
            Map<?, ?> data = json.readValue(payload, Map.class);
            Object deviceId = data.get("deviceId");
            if (deviceId != null) dispatch(new LiveEvent("device", null, deviceId.toString(), data));
        } catch (RuntimeException e) {
            log.debug("Ignoring malformed live payload: {}", e.getMessage());
        }
    }

    private void dispatch(LiveEvent e) {
        for (LiveSubscriber s : subscribers) {
            if (s.sees(e.deviceId())) s.offer(e);
        }
    }

    private Map<?, ?> payload(String payload) {
        if (payload == null) return Map.of();
        try {
            Map<?, ?> m = json.readValue(payload, Map.class);
            return m == null ? Map.of() : m;
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    // The agent writes deviceTimestamp as epoch seconds with a fraction; ISO text is accepted too
    private static String readingTime(Object deviceTimestamp) {
        try {
            if (deviceTimestamp instanceof Number n) {
                java.math.BigDecimal secs = new java.math.BigDecimal(n.toString());
                return Instant.ofEpochSecond(secs.longValue(), secs.remainder(java.math.BigDecimal.ONE).movePointRight(9).longValue()).toString();
            }
            if (deviceTimestamp instanceof String text && !text.isBlank()) return Instant.parse(text).toString();
        } catch (RuntimeException e) {
            // falls back to the arrival time
        }
        return null;
    }

    private static String time(String epochMillis) {
        try {
            return Instant.ofEpochMilli(Long.parseLong(epochMillis)).toString();
        } catch (RuntimeException e) {
            return null;
        }
    }
}
