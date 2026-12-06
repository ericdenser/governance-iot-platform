package com.eric.dataaccess.web;

import java.time.Duration;
import java.util.Optional;

import org.springframework.stereotype.Component;

import com.eric.dataaccess.security.Caller;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

// Per subject: at most N queries in any one-second window and M running at once (in memory, one instance)
@Component
public class SubjectQueryThrottle implements QueryThrottle {

    private static final Duration RETRY = Duration.ofSeconds(1);

    private static final class State {
        long windowStart;
        int inWindow;
        int running;
    }

    private final int perSecond;
    private final int concurrent;
    private final Cache<String, State> states = Caffeine.newBuilder().expireAfterAccess(Duration.ofMinutes(1)).build();

    public SubjectQueryThrottle(DataAccessLimits limits) {
        this.perSecond = limits.maxQueriesPerSecond();
        this.concurrent = limits.maxConcurrentPerSub();
    }

    @Override
    public Optional<Duration> admit(Caller caller) {
        State s = states.get(caller.sub(), k -> new State());
        synchronized (s) {
            long now = System.nanoTime();
            if (now - s.windowStart >= 1_000_000_000L) {
                s.windowStart = now;
                s.inWindow = 0;
            }
            if (s.inWindow >= perSecond || s.running >= concurrent) return Optional.of(RETRY);
            s.inWindow++;
            s.running++;
            return Optional.empty();
        }
    }

    @Override
    public void release(Caller caller) {
        State s = states.getIfPresent(caller.sub());
        if (s == null) return;
        synchronized (s) {
            if (s.running > 0) s.running--;
        }
    }
}
