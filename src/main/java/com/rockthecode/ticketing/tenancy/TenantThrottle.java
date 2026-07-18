package com.rockthecode.ticketing.tenancy;

import com.rockthecode.ticketing.metrics.Metrics;
import io.javalin.http.Context;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Per-tenant admission control — the fix for the break S11 actually measured,
 * built twice because the first instrument was wrong on purpose to learn from:
 *
 * The 52x interference came through the SHARED APP TIER: a sold-out on-sale
 * crowd's failing retries have no charge to pace them. The textbook bulkhead
 * (a per-tenant CONCURRENCY cap) barely shed at all — 4 requests out of a
 * 592/s storm — because fast-failing requests hold their slot for ~20ms:
 * a concurrency cap bounds RESIDENCY, and this storm's damage is RATE.
 * So the budget is a token bucket: each tenant gets tenant.max-rps sustained
 * (burst 2x), and excess is SHED with a 429, never queued — queueing would
 * transfer the wait to everyone, which is the disease this cures.
 *
 * This is S8's "shape demand" door, opened tenant-shaped: the noisy neighbor
 * pays for their own stampede. Doors up from here: weighted fair queuing
 * (idle capacity flows to whoever needs it), a concurrency bulkhead AS WELL
 * (against slow-request hogs — the other storm shape), distributed budgets
 * (this bucket is per app process; N replicas = N budgets), and full cell
 * isolation (their own app tier, not just their own database).
 */
public final class TenantThrottle {

    private final TenantDirectory directory;
    private final Metrics metrics;
    private final double maxRps;
    private final double burst;
    private final ConcurrentMap<Long, Bucket> buckets = new ConcurrentHashMap<>();

    private static final class Bucket {
        double tokens;
        long lastRefillNanos;

        Bucket(double burst) {
            this.tokens = burst;
            this.lastRefillNanos = System.nanoTime();
        }
    }

    public TenantThrottle(TenantDirectory directory, Metrics metrics, int maxRps) {
        this.directory = directory;
        this.metrics = metrics;
        this.maxRps = maxRps;
        this.burst = maxRps * 2.0;
        metrics.describe("tenant_shed_total",
                "Requests shed (429) because their tenant exceeded its request-rate budget");
    }

    /**
     * Attributes the request to the event's tenant (logs + counters) and spends
     * one token from that tenant's budget — or sheds the request.
     */
    public void admit(Context ctx, long eventId) {
        directory.tagRequest(eventId);
        Long organizer = directory.organizerOf(eventId);
        if (organizer == null) {
            return; // a 404 in the making — nobody's budget
        }
        Bucket bucket = buckets.computeIfAbsent(organizer, id -> new Bucket(burst));
        boolean admitted;
        synchronized (bucket) {
            long now = System.nanoTime();
            bucket.tokens = Math.min(burst,
                    bucket.tokens + (now - bucket.lastRefillNanos) / 1_000_000_000.0 * maxRps);
            bucket.lastRefillNanos = now;
            admitted = bucket.tokens >= 1.0;
            if (admitted) {
                bucket.tokens -= 1.0;
            }
        }
        if (!admitted) {
            metrics.increment("tenant_shed_total", "tenant", "org-" + organizer);
            ctx.header("Retry-After", "1");
            throw new TenantOverCapacityException("org-" + organizer);
        }
    }
}
