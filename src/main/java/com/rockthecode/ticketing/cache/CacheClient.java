package com.rockthecode.ticketing.cache;

import com.rockthecode.ticketing.metrics.Metrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.JedisPooled;

import java.util.function.Supplier;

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

    public CacheClient(String url, int ttlSeconds, Metrics metrics) {
        this.jedis = url == null ? null : new JedisPooled(url);
        this.ttlSeconds = ttlSeconds;
        this.metrics = metrics;
        metrics.describe("cache_requests_total", "Cache lookups by outcome (hit/miss/bypass)");
        metrics.describe("cache_fills_total", "Loader executions — database reads made on behalf of the cache");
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

    /** The whole cache-aside pattern, in one method: hit, or load-and-store. */
    public String readThrough(String key, Supplier<String> loader) {
        if (jedis == null) {
            return loader.get();
        }
        String cached = get(key);
        if (cached != null) {
            metrics.increment("cache_requests_total", "result", "hit");
            return cached;
        }
        metrics.increment("cache_requests_total", "result", "miss");
        metrics.increment("cache_fills_total");
        String loaded = loader.get();
        put(key, loaded);
        return loaded;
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
            jedis.setex(key, ttlSeconds, value);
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
