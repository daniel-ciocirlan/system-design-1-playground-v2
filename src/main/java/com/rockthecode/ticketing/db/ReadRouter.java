package com.rockthecode.ticketing.db;

import com.rockthecode.ticketing.metrics.Metrics;
import org.jdbi.v3.core.ConnectionException;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Function;

/**
 * Decides, per read, which database answers it: the primary (always current,
 * always the write bottleneck) or the streaming replica (scales out, but serves
 * the recent past — replication is asynchronous, so the replica is always some
 * amount behind).
 *
 * Only READS come through here. Writes, transactional read-modify-write work,
 * and session lookups stay on the primary jdbi they always used — a router you
 * have to reason about on the write path would be a liability, not a lever.
 *
 * The replica is an optimization, never a dependency: if its pool cannot even
 * produce a connection, the read runs on the primary and a counter records the
 * save. Losing the replica costs headroom, not availability.
 */
public final class ReadRouter {

    /** Where reads.route points routed reads. */
    public enum Route { PRIMARY, REPLICA }

    private static final Logger log = LoggerFactory.getLogger(ReadRouter.class);

    private final Jdbi primary;
    private final Jdbi replica; // null when db.replica-url is not configured
    private final Route route;
    private final Metrics metrics;

    public ReadRouter(Jdbi primary, Jdbi replica, Route route, Metrics metrics) {
        this.primary = primary;
        this.replica = replica;
        this.route = route;
        this.metrics = metrics;
        metrics.describe("db_reads_total", "Routed read units by the pool that served them");
        metrics.describe("replica_fallback_total",
                "Routed reads that fell back to the primary because the replica had no connection");
    }

    /** Runs one read unit (one handle, one consistent snapshot) on the routed pool. */
    public <T> T read(Function<Handle, T> work) {
        if (route == Route.PRIMARY || replica == null) {
            return onPrimary(work);
        }
        return onReplica(work);
    }

    private <T> T onPrimary(Function<Handle, T> work) {
        metrics.increment("db_reads_total", "pool", "primary");
        return primary.withHandle(work::apply);
    }

    private <T> T onReplica(Function<Handle, T> work) {
        metrics.increment("db_reads_total", "pool", "replica");
        try {
            return replica.withHandle(work::apply);
        } catch (ConnectionException e) {
            // no connection means the replica is down or its pool is exhausted —
            // either way this read belongs on the primary, not in a 500
            metrics.increment("replica_fallback_total");
            log.warn("replica unavailable, read falling back to primary: {}", e.getMessage());
            return onPrimary(work);
        }
    }
}
