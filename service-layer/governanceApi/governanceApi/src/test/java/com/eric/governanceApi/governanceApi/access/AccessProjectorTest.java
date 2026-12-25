package com.eric.governanceApi.governanceApi.access;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.eric.governanceApi.governanceApi.access.service.AccessProjector;
import com.eric.governanceApi.governanceApi.access.service.AccessSnapshot;
import com.eric.governanceApi.governanceApi.access.service.AccessSnapshots;
import com.eric.governanceApi.governanceApi.access.service.AccessWriter;
import com.eric.governanceApi.governanceApi.shared.event.AccessChanged;

// Changes in a burst cost one rebuild; a failed rebuild is retried on the next tick
class AccessProjectorTest {

    private final AccessSnapshots snapshots = mock(AccessSnapshots.class);
    private final AccessWriter writer = mock(AccessWriter.class);
    private final AccessProjector projector = new AccessProjector(snapshots, writer, 1000, 300_000);
    private final AccessSnapshot snap = new AccessSnapshot(Map.of(), Map.of());

    @Test
    void manyChangesInARowRebuildOnce() {
        when(snapshots.build()).thenReturn(snap);

        projector.onChange(new AccessChanged("a"));
        projector.onChange(new AccessChanged("b"));
        projector.onChange(new AccessChanged("c"));
        projector.flushIfDirty();
        projector.flushIfDirty();

        verify(writer, times(1)).write(any());
    }

    @Test
    void aFailedBuildKeepsItDirtyForTheNextTick() {
        when(snapshots.build()).thenThrow(new RuntimeException("db down")).thenReturn(snap);

        projector.onChange(new AccessChanged("a"));
        projector.flushIfDirty();
        projector.flushIfDirty();

        verify(snapshots, times(2)).build();
        verify(writer, times(1)).write(snap);
    }

    @Test
    void nothingChangedNothingWritten() {
        projector.flushIfDirty();

        verify(writer, times(0)).write(any());
    }

    @Test
    void aFailedRedisWriteKeepsItDirtyForTheNextTick() {
        when(snapshots.build()).thenReturn(snap);
        org.mockito.Mockito.doThrow(new RuntimeException("redis down")).doNothing().when(writer).write(any());

        projector.onChange(new AccessChanged("a"));
        projector.flushIfDirty();
        projector.flushIfDirty();

        verify(writer, times(2)).write(snap);
    }

    // Waits on a semaphore: verify(timeout) can block the very call it waits for in a JVM that has just started
    @Test
    void aChangeIsFlushedByTheProjectorsOwnThread() throws InterruptedException {
        Semaphore writes = new Semaphore(0);
        when(snapshots.build()).thenReturn(snap);
        doAnswer(call -> { writes.release(); return null; }).when(writer).write(snap);
        AccessProjector running = new AccessProjector(snapshots, writer, 50, 3_600_000);
        running.start();
        try {
            assertThat(writes.tryAcquire(5, TimeUnit.SECONDS)).as("full rebuild at startup").isTrue();
            running.onChange(new AccessChanged("a"));
            assertThat(writes.tryAcquire(5, TimeUnit.SECONDS)).as("rebuild after the change").isTrue();
        } finally {
            running.stop();
        }
    }
}
