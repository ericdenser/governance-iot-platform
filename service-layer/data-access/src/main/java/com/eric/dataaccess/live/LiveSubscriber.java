package com.eric.dataaccess.live;

import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

import com.eric.dataaccess.security.Caller;

// One live connection: a bounded queue drained by its own virtual thread, so a slow client only slows itself
public abstract class LiveSubscriber {

    private final Caller caller;
    private final Set<String> requestedDevices;
    private final String requestedGroup;
    private final BlockingQueue<LiveEvent> queue;
    private volatile Set<String> allowed = Set.of();
    private volatile boolean closed;
    private volatile String skipUpTo;
    private volatile Runnable onClosed = () -> {};

    protected LiveSubscriber(Caller caller, Set<String> requestedDevices, String requestedGroup, int queueSize) {
        this.caller = caller;
        this.requestedDevices = Set.copyOf(requestedDevices);
        this.requestedGroup = requestedGroup;
        this.queue = new ArrayBlockingQueue<>(queueSize);
    }

    public Caller caller() {
        return caller;
    }

    Set<String> requestedDevices() {
        return requestedDevices;
    }

    String requestedGroup() {
        return requestedGroup;
    }

    Set<String> allowed() {
        return allowed;
    }

    void allow(Set<String> devices) {
        this.allowed = Set.copyOf(devices);
    }

    boolean sees(String deviceId) {
        return allowed.contains(deviceId);
    }

    // Telemetry already sent by the resume replay is dropped when it also arrives live
    void skipUpTo(String streamId) {
        this.skipUpTo = streamId;
    }

    public boolean isClosed() {
        return closed;
    }

    boolean offer(LiveEvent e) {
        if (closed) return false;
        if (!queue.offer(e)) {
            close("slow");
            return false;
        }
        return true;
    }

    // Set before the hub registers this subscriber, so a close at any moment unregisters it
    void attach(Runnable onClosed) {
        this.onClosed = onClosed;
    }

    // The subscriber's own thread runs the resume replay (if any), then delivers live events
    void start(ReplayTask replay) {
        Thread.ofVirtual().name("live-" + caller.sub()).start(() -> {
            if (replay != null) {
                try {
                    replay.run();
                } catch (Exception e) {
                    close("replay failed");
                    return;
                }
            }
            drain();
        });
    }

    @FunctionalInterface
    interface ReplayTask {
        void run() throws Exception;
    }

    private void drain() {
        try {
            while (!closed) {
                LiveEvent e = queue.poll(1, TimeUnit.SECONDS);
                if (e == null || alreadySent(e)) continue;
                send(e);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Exception ex) {
            close("send failed");
        }
    }

    private boolean alreadySent(LiveEvent e) {
        String limit = skipUpTo;
        return limit != null && "telemetry".equals(e.event()) && StreamIds.compare(e.id(), limit) <= 0;
    }

    // Cheap on the caller's thread (often the hub's); the socket teardown, which may block, runs on its own thread
    public final void close(String reason) {
        synchronized (this) {
            if (closed) return;
            closed = true;
        }
        queue.clear();
        onClosed.run();
        Thread.ofVirtual().name("live-close-" + caller.sub()).start(() -> onClose(reason));
    }

    protected abstract void send(LiveEvent e) throws Exception;

    protected abstract void onClose(String reason);
}
