package com.eric.dataaccess.scope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.eric.dataaccess.security.Caller;
import com.eric.dataaccess.support.Containers;

// What a caller sees comes only from the projection; anything else is "not found"
class AccessScopeTest {

    private static final Caller ANA = new Caller("ana", false);
    private static final Caller ADMIN = new Caller("root", true);

    private AccessScope scope;

    @BeforeEach
    void seed() {
        Containers.twoFarms();
        scope = new AccessScope(Containers.redis());
    }

    @Test
    void userSeesOnlyHerDevices() {
        assertEquals(Set.of("d1", "d2"), scope.visibleDevices(ANA));
    }

    @Test
    void adminSeesEveryDevice() {
        assertEquals(Set.of("d1", "d2", "d3"), scope.visibleDevices(ADMIN));
    }

    @Test
    void subWithoutKeySeesNothing() {
        assertTrue(scope.visibleDevices(new Caller("ghost", false)).isEmpty());
    }

    @Test
    void otherFarmDeviceIsNotFound() {
        assertThrows(NotFoundException.class, () -> scope.requireDevice(ANA, "d3"));
    }

    @Test
    void oneForeignIdFailsTheWholeList() {
        assertThrows(NotFoundException.class, () -> scope.requireDevices(ANA, List.of("d1", "d3")));
    }

    @Test
    void otherFarmGroupIsNotFound() {
        assertThrows(NotFoundException.class, () -> scope.devicesOfGroup(ANA, "g2"));
    }

    @Test
    void ownGroupListsItsDevices() {
        assertEquals(Set.of("d1", "d2"), scope.devicesOfGroup(ANA, "g1"));
    }

    @Test
    void dataReaderIsScopedLikeAUser() {
        assertEquals(Set.of("d3"), scope.visibleDevices(new Caller("svc", false)));
    }

    @Test
    void cachedScopeFollowsANewVersion() {
        scope.visibleDevices(ANA);
        Containers.redis().opsForSet().remove("access:sub:ana", "d2");
        Containers.bumpVersion();

        assertEquals(Set.of("d1"), scope.visibleDevices(ANA));
    }

    @Test
    void staleScopeIsDroppedEvenIfVersionRepeats() {
        java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong();
        AccessScope timed = new AccessScope(Containers.redis(), now::get);
        assertEquals(Set.of("d1", "d2"), timed.visibleDevices(ANA));

        // same version (e.g. a reset Redis counted back up to it), different content
        Containers.redis().opsForSet().remove("access:sub:ana", "d2");
        assertEquals(Set.of("d1", "d2"), timed.visibleDevices(ANA));
        now.addAndGet(java.time.Duration.ofSeconds(61).toNanos());
        assertEquals(Set.of("d1"), timed.visibleDevices(ANA));
    }

    @Test
    void unchangedVersionSkipsTheSetRead() {
        StringRedisTemplate counting = spy(Containers.redis());
        AccessScope cached = new AccessScope(counting);

        cached.visibleDevices(ANA);
        cached.visibleDevices(ANA);

        verify(counting, times(1)).opsForSet();
    }
}
