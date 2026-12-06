package com.eric.dataaccess.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

// The cache is bounded by points held, never runs a query twice at once, and never keeps a failure
@ExtendWith(OutputCaptureExtension.class)
class QueryCacheTest {

    private static final Duration TTL = Duration.ofMinutes(5);

    private final AtomicInteger loads = new AtomicInteger();

    private QueryCache cache(int points) {
        return new QueryCache(TelemetryRequestTest.limits(points, Duration.ofSeconds(30)));
    }

    private Integer load(int weight) {
        loads.incrementAndGet();
        return weight;
    }

    @Test
    void entryHeavierThanTheBudgetIsNotKept() {
        QueryCache c = cache(10);
        c.get("a", TTL, () -> load(20), w -> w);
        c.cleanUp();
        c.get("a", TTL, () -> load(20), w -> w);
        assertEquals(2, loads.get());
    }

    @Test
    void budgetIsCountedInPoints() {
        QueryCache c = cache(10);
        c.get("a", TTL, () -> load(6), w -> w);
        c.get("b", TTL, () -> load(6), w -> w);
        c.cleanUp();
        assertTrue(c.weightedPoints() <= 10);
    }

    @Test
    void identicalMissesShareOneLoad() throws Exception {
        QueryCache c = cache(1_000);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> first = pool.submit(() -> c.get("k", TTL, () -> {
                loads.incrementAndGet();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return 1;
            }, w -> w));
            Thread.sleep(100);
            Future<Integer> second = pool.submit(() -> c.get("k", TTL, () -> load(1), w -> w));
            Thread.sleep(100);
            release.countDown();
            assertEquals(1, first.get(5, TimeUnit.SECONDS));
            assertEquals(1, second.get(5, TimeUnit.SECONDS));
            assertEquals(1, loads.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void failedLoadIsNotCached(CapturedOutput out) {
        QueryCache c = cache(1_000);
        assertThrows(IllegalStateException.class, () -> c.get("k", TTL, () -> {
            throw new IllegalStateException("influx down");
        }, (Integer w) -> w));
        assertEquals(7, c.get("k", TTL, () -> load(7), w -> w));
        assertTrue(!out.getAll().contains("Exception thrown during asynchronous load"), "a failed query must not dump a cache stack trace");
    }
}
