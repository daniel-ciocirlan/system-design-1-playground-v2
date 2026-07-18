package com.rockthecode.ticketing.tenancy;

import com.rockthecode.ticketing.db.ReadRouter;
import com.rockthecode.ticketing.metrics.Metrics;
import org.slf4j.MDC;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Who does this request belong to? The organizer IS the tenant boundary of
 * this business, and almost every interesting request is event-scoped — so
 * tenant attribution is "whose event is being touched", answered from an
 * in-memory directory (event -> organizer) backed by the shared catalog.
 * An event never changes owners, so the cache never invalidates.
 *
 * Attribution feeds two sinks: the MDC (every log line of a request carries
 * tenant=org-N) and a per-tenant request counter. A per-tenant DURATION
 * histogram is deliberately absent — tenants x routes x buckets is exactly
 * the cardinality explosion S6 warned about; at this catalog's ~5 tenants a
 * counter tells the interference story and the load generator measures the
 * latency. At 10,000 tenants neither label survives — that door is called
 * "exemplars / per-tenant aggregation pipeline" and it stays shut here.
 */
public final class TenantDirectory {

    private final ReadRouter reads;
    private final Metrics metrics;
    private final ConcurrentMap<Long, Long> organizerByEvent = new ConcurrentHashMap<>();

    public TenantDirectory(ReadRouter reads, Metrics metrics) {
        this.reads = reads;
        this.metrics = metrics;
        metrics.describe("tenant_http_requests_total",
                "Event-scoped requests attributed to the tenant (organizer) whose data they touch");
    }

    /** The owning organizer of an event, or null if the event is unknown. */
    public Long organizerOf(long eventId) {
        Long cached = organizerByEvent.get(eventId);
        if (cached != null) {
            return cached;
        }
        Long fetched = reads.read(handle -> handle
                .createQuery("select organizer_id from events where id = :id")
                .bind("id", eventId)
                .mapTo(Long.class)
                .findOne().orElse(null));
        if (fetched != null) {
            organizerByEvent.put(eventId, fetched);
        }
        // unknown events are not cached: the 404 path stays cheap to attack-probe
        return fetched;
    }

    /** Tags the current request (logs + metrics) with the event's tenant. */
    public void tagRequest(long eventId) {
        Long organizer = organizerOf(eventId);
        if (organizer == null) {
            return; // a 404 in the making — nobody's tenant
        }
        String tenant = "org-" + organizer;
        MDC.put("tenant", tenant);
        metrics.increment("tenant_http_requests_total", "tenant", tenant);
    }
}
