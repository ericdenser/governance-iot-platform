package com.eric.governanceApi.governanceApi.access.service;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.NestedRuntimeException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.eric.governanceApi.governanceApi.shared.event.AccessChanged;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;

// Keeps the Redis access copy equal to the database: rebuilt within a second of a change, and in full every 5 min.
// Runs on its own thread so slow scheduled jobs elsewhere never delay a revocation.
@Slf4j
@Component
public class AccessProjector {

    private final AccessSnapshots snapshots;
    private final AccessWriter writer;
    private final long debounceMs;
    private final long rebuildMs;
    private final AtomicBoolean dirty = new AtomicBoolean(false);
    private ScheduledExecutorService executor;

    public AccessProjector(AccessSnapshots snapshots, AccessWriter writer,
                           @Value("${app.access.debounce-ms:1000}") long debounceMs,
                           @Value("${app.access.rebuild-ms:300000}") long rebuildMs) {
        this.snapshots = snapshots;
        this.writer = writer;
        this.debounceMs = debounceMs;
        this.rebuildMs = rebuildMs;
    }

    // Started once the application is up: a full rebuild first, then the two timers
    @EventListener(ApplicationReadyEvent.class)
    public synchronized void start() {
        if (executor != null) return;
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "access-projector");
            t.setDaemon(true);
            return t;
        });
        executor.execute(this::rebuild);
        executor.scheduleWithFixedDelay(this::flushIfDirty, debounceMs, debounceMs, TimeUnit.MILLISECONDS);
        executor.scheduleWithFixedDelay(this::rebuild, rebuildMs, rebuildMs, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    public synchronized void stop() {
        if (executor != null) executor.shutdownNow();
        executor = null;
    }

    // Only after commit: a rolled back change must not reach Redis
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onChange(AccessChanged event) {
        dirty.set(true);
    }

    // Changes in a burst (e.g. ten devices added to a group) cost one rebuild
    public void flushIfDirty() {
        if (dirty.getAndSet(false)) rebuild();
    }

    // Build and write together, so an older picture never overwrites a newer one
    public synchronized void rebuild() {
        try {
            writer.write(snapshots.build());
        } catch (RuntimeException e) {
            dirty.set(true);
            // an outage is one line; anything else is a bug and keeps its stack trace
            log.warn("Projeção de acesso não atualizada, nova tentativa em seguida: {}", e.getMessage(),
                    e instanceof NestedRuntimeException ? null : e);
        }
    }
}
