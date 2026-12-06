package com.eric.dataaccess.telemetry;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

import org.springframework.stereotype.Component;

import com.eric.dataaccess.web.DataAccessLimits;
import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;

// Query results by normalized query, bounded by points held; identical misses share one load; only used after the scope check
@Component
public class QueryCache {

    // A failed load completes normally with its error, so the cache never keeps it nor logs it as an async failure
    private record Entry(Object value, Duration ttl, int weight, RuntimeException error) {}

    private final AsyncCache<String, Entry> cache;

    public QueryCache(DataAccessLimits limits) {
        this.cache = Caffeine.newBuilder()
                .maximumWeight(limits.cache().maxPoints())
                .weigher((String k, Entry e) -> e.weight())
                .expireAfter(new Expiry<String, Entry>() {
                    public long expireAfterCreate(String k, Entry e, long now) {
                        return e.ttl().toNanos();
                    }

                    public long expireAfterUpdate(String k, Entry e, long now, long current) {
                        return e.ttl().toNanos();
                    }

                    public long expireAfterRead(String k, Entry e, long now, long current) {
                        return current;
                    }
                })
                .buildAsync();
    }

    public <T> T get(String key, Duration ttl, Supplier<T> loader) {
        return get(key, ttl, loader, v -> 1);
    }

    // The caller's thread runs the load; concurrent callers of the same key wait for it; a failure is never kept
    @SuppressWarnings("unchecked")
    public <T> T get(String key, Duration ttl, Supplier<T> loader, ToIntFunction<T> weigher) {
        CompletableFuture<Entry> mine = new CompletableFuture<>();
        CompletableFuture<Entry> prior = cache.asMap().putIfAbsent(key, mine);
        if (prior != null) {
            Entry shared = prior.join();
            if (shared.error() != null) throw shared.error();
            return (T) shared.value();
        }
        try {
            T value = loader.get();
            mine.complete(new Entry(value, ttl, Math.max(1, weigher.applyAsInt(value)), null));
            return value;
        } catch (RuntimeException e) {
            cache.asMap().remove(key, mine);
            mine.complete(new Entry(null, ttl, 1, e));
            throw e;
        }
    }

    public long weightedPoints() {
        return cache.synchronous().policy().eviction().flatMap(e -> e.weightedSize().stream().boxed().findFirst()).orElse(0L);
    }

    public void cleanUp() {
        cache.synchronous().cleanUp();
    }
}
