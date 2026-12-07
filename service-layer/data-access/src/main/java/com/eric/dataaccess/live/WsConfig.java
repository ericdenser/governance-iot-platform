package com.eric.dataaccess.live;

import java.util.Map;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

import com.eric.dataaccess.scope.NotFoundException;
import com.eric.dataaccess.security.Caller;
import com.eric.dataaccess.web.DataAccessLimits;

// WebSocket at /data/v1/ws: the handshake is a normal authenticated request; filter, scope and limits are checked there
@Configuration
@EnableWebSocket
public class WsConfig implements WebSocketConfigurer {

    static final String CALLER = "caller";
    static final String REQUEST = "request";
    private static final String SLOT = "data_access.ws.slot";

    private final WsHandler handler;
    private final LiveHub hub;
    private final ConnectionLimiter limiter;
    private final DataAccessLimits limits;

    public WsConfig(WsHandler handler, LiveHub hub, ConnectionLimiter limiter, DataAccessLimits limits) {
        this.handler = handler;
        this.hub = hub;
        this.limiter = limiter;
        this.limits = limits;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/data/v1/ws").addInterceptors(new HandshakeInterceptor() {
            @Override
            public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler h, Map<String, Object> attrs) {
                Authentication auth = SecurityContextHolder.getContext().getAuthentication();
                var q = UriComponentsBuilder.fromUri(request.getURI()).build().getQueryParams();
                try {
                    Caller caller = Caller.from(auth);
                    LiveRequest req = LiveRequest.of(q.getFirst("devices"), q.getFirst("group"), q.getFirst("lastEventId"), limits);
                    hub.check(caller, req.devices(), req.group());
                    limiter.acquire(caller);
                    attrs.put(CALLER, caller);
                    attrs.put(REQUEST, req);
                    if (request instanceof ServletServerHttpRequest r) r.getServletRequest().setAttribute(SLOT, caller);
                    return true;
                } catch (NotFoundException e) {
                    response.setStatusCode(HttpStatus.NOT_FOUND);
                } catch (IllegalArgumentException e) {
                    response.setStatusCode(HttpStatus.BAD_REQUEST);
                } catch (ResponseStatusException e) {
                    response.setStatusCode(e.getStatusCode());
                }
                return false;
            }

            @Override
            // the upgrade can still fail after the slot was taken (missing Upgrade headers, bad version): give it back
            public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler h, Exception e) {
                if (!(request instanceof ServletServerHttpRequest r) || !(r.getServletRequest().getAttribute(SLOT) instanceof Caller caller)) return;
                int status = response instanceof ServletServerHttpResponse s ? s.getServletResponse().getStatus() : 0;
                if (e != null || status != HttpStatus.SWITCHING_PROTOCOLS.value()) limiter.release(caller);
            }
        });
    }
}
