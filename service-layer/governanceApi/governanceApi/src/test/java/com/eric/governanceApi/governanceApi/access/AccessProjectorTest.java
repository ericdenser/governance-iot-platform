package com.eric.governanceApi.governanceApi.access;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;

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

    @Test
    void aChangeIsFlushedByTheProjectorsOwnThread() {
        when(snapshots.build()).thenReturn(snap);
        AccessProjector running = new AccessProjector(snapshots, writer, 50, 3_600_000);
        running.start();
        try {
            org.mockito.Mockito.clearInvocations(writer);
            running.onChange(new AccessChanged("a"));
            verify(writer, org.mockito.Mockito.timeout(2000).atLeastOnce()).write(snap);
        } finally {
            running.stop();
        }
    }
}
