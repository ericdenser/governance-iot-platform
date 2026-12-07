package com.eric.dataaccess.live;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import com.eric.dataaccess.security.Caller;
import com.eric.dataaccess.web.DataAccessLimits;

// Open live connections per subject and in total; a slot is held until the connection closes
@Component
public class ConnectionLimiter {

    private final int perSub;
    private final int total;
    private final Map<String, Integer> bySub = new ConcurrentHashMap<>();
    private int open;

    public ConnectionLimiter(DataAccessLimits limits) {
        this.perSub = limits.stream().maxPerSub();
        this.total = limits.stream().maxConnections();
    }

    public synchronized void acquire(Caller c) {
        if (open >= total) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Limite de conexões ao vivo do serviço atingido");
        int mine = bySub.getOrDefault(c.sub(), 0);
        if (mine >= perSub) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "No máximo " + perSub + " conexões ao vivo por credencial");
        bySub.put(c.sub(), mine + 1);
        open++;
    }

    public synchronized void release(Caller c) {
        Integer mine = bySub.get(c.sub());
        if (mine == null) return;
        if (mine <= 1) bySub.remove(c.sub());
        else bySub.put(c.sub(), mine - 1);
        open--;
    }
}
