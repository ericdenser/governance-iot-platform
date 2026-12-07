package com.eric.dataaccess.live;

import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.eric.dataaccess.security.Caller;
import com.eric.dataaccess.web.DataAccessLimits;

@RestController
public class SseController {

    private final LiveHub hub;
    private final ConnectionLimiter limiter;
    private final DataAccessLimits limits;

    public SseController(LiveHub hub, ConnectionLimiter limiter, DataAccessLimits limits) {
        this.hub = hub;
        this.limiter = limiter;
        this.limits = limits;
    }

    // Live telemetry and device state of the caller's devices; reconnecting with Last-Event-ID resumes
    @GetMapping("/data/v1/stream")
    public SseEmitter stream(@RequestParam(required = false) String devices, @RequestParam(required = false) String group,
                             @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId, Authentication auth) {
        Caller caller = Caller.from(auth);
        LiveRequest req = LiveRequest.of(devices, group, lastEventId, limits);
        limiter.acquire(caller);
        SseEmitter emitter = new SseEmitter(0L);
        Subscriber sub = new Subscriber(caller, req, emitter);
        emitter.onCompletion(() -> sub.close("client gone"));
        emitter.onError(e -> sub.close("client gone"));
        try {
            hub.connect(sub, req.lastEventId());
        } catch (RuntimeException e) {
            sub.close("refused");
            throw e;
        }
        return emitter;
    }

    private final class Subscriber extends LiveSubscriber {

        private final SseEmitter emitter;

        Subscriber(Caller caller, LiveRequest req, SseEmitter emitter) {
            super(caller, req.devices(), req.group(), limits.stream().queueSize());
            this.emitter = emitter;
        }

        @Override
        protected void send(LiveEvent e) throws Exception {
            if (LiveHub.HEARTBEAT.equals(e.event())) {
                emitter.send(SseEmitter.event().comment("hb"));
                return;
            }
            SseEmitter.SseEventBuilder b = SseEmitter.event().name(e.event()).data(e.data(), MediaType.APPLICATION_JSON);
            if (e.id() != null) b.id(e.id());
            emitter.send(b);
        }

        @Override
        protected void onClose(String reason) {
            limiter.release(caller());
            try {
                if (!"client gone".equals(reason)) emitter.send(SseEmitter.event().name("closed").data(java.util.Map.of("reason", reason), MediaType.APPLICATION_JSON));
            } catch (Exception ignored) {
                // client already gone
            }
            emitter.complete();
        }
    }
}
