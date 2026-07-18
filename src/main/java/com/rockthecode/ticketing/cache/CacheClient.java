package com.rockthecode.ticketing.cache;

import com.rockthecode.ticketing.metrics.Metrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.JedisPooled;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Cache-aside over Redis, hand-rolled: look in the cache, on a miss load from
 * the database and store the result with a TTL. No annotations, no framework —
 * the caching policy is code you can read, because the policy IS the risk.
 *
 * The cache is CAPACITY, never a dependency (the S9 replica rule again): a
 * null url disables it entirely, and any Redis error — down, slow, full — is
 * treated as a miss and counted, not thrown. Nothing durable lives here; the
 * database remains the only truth, the cache is a copy of it that admits to
 * being one (the TTL is that admission).
 */
public final class CacheClient implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(CacheClient.class);

    private final JedisPooled jedis; // null = cache disabled, every read misses through
    private final Metrics metrics;
    private final int ttlSeconds;
    // single-flight registry: at most ONE loader per key per process; latecomers
    // wait on the leader's latch instead of running their own database load
    private final ConcurrentMap<String, CountDownLatch> inFlight = new ConcurrentHashMap<>();

    public CacheClient(String url, int ttlSeconds, Metrics metrics) {
        this.jedis = url == null ? null : new JedisPooled(url);
        this.ttlSeconds = ttlSeconds;
        this.metrics = metrics;
        metrics.describe("cache_requests_total", "Cache lookups by outcome (hit/miss/bypass)");
        metrics.describe("cache_fills_total", "Loader executions — database reads made on behalf of the cache");
        metrics.describe("cache_invalidations_total", "Keys deleted because a write changed their truth");
        metrics.describe("cache_singleflight_waits_total",
                "Misses that waited for another request's fill instead of loading");
        metrics.describe("cache_errors_total", "Redis operations that failed and were treated as misses");
        if (jedis != null) {
            log.info("cache client started: url={}, ttlSeconds={}", url, ttlSeconds);
        }
    }

    public boolean enabled() {
        return jedis != null;
    }

    /** A read that chose not to consult the cache (e.g. it carries a consistency token). */
    public void recordBypass() {
        metrics.increment("cache_requests_total", "result", "bypass");
    }

    /**
     * The whole cache-aside pattern, in one method: hit, or load-and-store —
     * with single-flight on the load. When a hot key expires under a crowd,
     * every reader misses at once; without this, every one of them runs the
     * full database load (measured: 64 readers, 64 loads). With it, one leader
     * loads per PROCESS and everyone else waits for its fill — a herd of two
     * (one per app replica). Collapsing those two needs a distributed lock:
     * a named door, deliberately not opened for a 2x.
     *
     * The loader receives the key's FRESHNESS FLOOR (or null): the WAL position
     * stored by the last invalidation. A fill that reads at-or-past the floor
     * can never re-cache the pre-write past — without it, a correct invalidation
     * followed by a fill from the lagging replica pins staleness for a full TTL
     * (measured: 32.6s — worse than no invalidation over no cache).
     */
    public String readThrough(String key, Function<String, String> loader) {
        if (jedis == null) {
            return loader.apply(null);
        }
        String cached = get(key);
        if (cached != null) {
            metrics.increment("cache_requests_total", "result", "hit");
            return cached;
        }
        metrics.increment("cache_requests_total", "result", "miss");

        CountDownLatch mine = new CountDownLatch(1);
        CountDownLatch leader = inFlight.putIfAbsent(key, mine);
        if (leader == null) {
            try {
                return fill(key, loader);
            } finally {
                inFlight.remove(key);
                mine.countDown();
            }
        }
        metrics.increment("cache_singleflight_waits_total");
        awaitQuietly(leader);
        String filled = get(key);
        if (filled != null) {
            return filled;
        }
        // the leader failed (or its entry was already invalidated) — load rather
        // than loop; a herd of stragglers here means something worse is wrong
        return fill(key, loader);
    }

    /**
     * Deletes a key because a write made it wrong, and records the write's WAL
     * position as the key's freshness floor: whoever refills must read a
     * database state at-or-past it. A failed delete is logged, not thrown —
     * the TTL is the backstop.
     */
    public void invalidate(String key, String floorToken) {
        if (jedis == null) {
            return;
        }
        try {
            jedis.del(key);
            if (floorToken != null) {
                // outlives the entry it guards (2x TTL): a floor that expired
                // early would let a late fill quietly resurrect the past
                jedis.setex(floorKey(key), ttlSeconds * 2, floorToken);
            }
            metrics.increment("cache_invalidations_total");
        } catch (RuntimeException e) {
            metrics.increment("cache_errors_total");
            log.warn("cache invalidation failed for {} — entry stays until TTL: {}", key, e.getMessage());
        }
    }

    private String fill(String key, Function<String, String> loader) {
        metrics.increment("cache_fills_total");
        String loaded = loader.apply(get(floorKey(key)));
        put(key, loaded);
        return loaded;
    }

    private static String floorKey(String key) {
        return "floor:" + key;
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            // bounded: a stuck leader must not strand its waiters forever
            latch.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private String get(String key) {
        try {
            return jedis.get(key);
        } catch (RuntimeException e) {
            // a broken cache must degrade into a slower system, not a failing one
            metrics.increment("cache_errors_total");
            log.warn("cache get failed for {} — treating as miss: {}", key, e.getMessage());
            return null;
        }
    }

    private void put(String key, String value) {
        try {
            // why jitter: entries warmed together expire together, and synchronized
            // expiry is a synchronized herd — ±10% decorrelates the timers
            int jittered = ttlSeconds + ThreadLocalRandom.current()
                    .nextInt(-ttlSeconds / 10, ttlSeconds / 10 + 1);
            jedis.setex(key, Math.max(1, jittered), value);
        } catch (RuntimeException e) {
            metrics.increment("cache_errors_total");
            log.warn("cache put failed for {} — serving uncached: {}", key, e.getMessage());
        }
    }

    @Override
    public void close() {
        if (jedis != null) {
            jedis.close();
        }
    }
}
