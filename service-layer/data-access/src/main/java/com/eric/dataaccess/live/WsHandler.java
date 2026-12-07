package com.eric.dataaccess.live;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.PingMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import com.eric.dataaccess.security.Caller;
import com.eric.dataaccess.web.DataAccessLimits;

import tools.jackson.databind.json.JsonMapper;

// Same events as SSE, one JSON text frame each: {"event","id","data"}; heartbeats are WebSocket pings
@Component
public class WsHandler extends TextWebSocketHandler {

    private static final String SUBSCRIBER = "subscriber";

    private final LiveHub hub;
    private final ConnectionLimiter limiter;
    private final DataAccessLimits limits;
    private final JsonMapper json;

    public WsHandler(LiveHub hub, ConnectionLimiter limiter, DataAccessLimits limits, JsonMapper json) {
        this.hub = hub;
        this.limiter = limiter;
        this.limits = limits;
        this.json = json;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        Caller caller = (Caller) session.getAttributes().get(WsConfig.CALLER);
        LiveRequest req = (LiveRequest) session.getAttributes().get(WsConfig.REQUEST);
        Subscriber sub = new Subscriber(caller, req, session);
        session.getAttributes().put(SUBSCRIBER, sub);
        try {
            hub.connect(sub, req.lastEventId());
        } catch (RuntimeException e) {
            sub.close("refused");
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        if (session.getAttributes().get(SUBSCRIBER) instanceof Subscriber s) s.close("client gone");
    }

    private final class Subscriber extends LiveSubscriber {

        private final WebSocketSession session;

        Subscriber(Caller caller, LiveRequest req, WebSocketSession session) {
            super(caller, req.devices(), req.group(), limits.stream().queueSize());
            this.session = session;
        }

        @Override
        protected void send(LiveEvent e) throws Exception {
            if (LiveHub.HEARTBEAT.equals(e.event())) {
                session.sendMessage(new PingMessage());
                return;
            }
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("event", e.event());
            frame.put("id", e.id());
            frame.put("data", e.data());
            session.sendMessage(new TextMessage(json.writeValueAsString(frame)));
        }

        @Override
        protected void onClose(String reason) {
            limiter.release(caller());
            try {
                if (session.isOpen()) session.close("client gone".equals(reason) ? CloseStatus.NORMAL : CloseStatus.POLICY_VIOLATION.withReason(reason));
            } catch (Exception ignored) {
                // already closed
            }
        }
    }
}
