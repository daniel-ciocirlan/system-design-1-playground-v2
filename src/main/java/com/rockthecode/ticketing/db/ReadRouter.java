package com.rockthecode.ticketing.db;

import com.rockthecode.ticketing.metrics.Metrics;
import org.jdbi.v3.core.ConnectionException;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;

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
 * The RYW route is the whole S9 lesson, hand-rolled where you can read it:
 * every WAL position is a point on one totally ordered timeline. A write mints
 * a token — the primary's WAL position AFTER its commit ({@link #mintToken()}).
 * A read that carries the token runs on the replica only if the replica has
 * REPLAYED past that position ({@code pg_last_wal_replay_lsn() >= token});
 * otherwise the replica would answer from a past that predates the caller's own
 * write, so the read runs on the primary instead. No token = no freshness
 * claim = the replica's recent past is, by definition, good enough.
 *
 * The replica is an optimization, never a dependency: if its pool cannot even
 * produce a connection, the read runs on the primary and a counter records the
 * save. Losing the replica costs headroom, not availability.
 */
public final class ReadRouter {

    /** Where reads.route points routed reads. */
    public enum Route { PRIMARY, REPLICA, RYW }

    /** Carries a write's WAL position from its response to the reads that follow it. */
    public static final String TOKEN_HEADER = "X-Consistency-Token";

    // pg_lsn text form, e.g. "0/1A2B3C4" — anything else is not a position we minted
    private static final Pattern LSN = Pattern.compile("[0-9A-Fa-f]{1,8}/[0-9A-Fa-f]{1,8}");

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
        metrics.describe("ryw_behind_reads_total",
                "Token-carrying reads sent to the primary because the replica had not replayed the token yet");
    }

    /** A read with no freshness requirement (no token). */
    public <T> T read(Function<Handle, T> work) {
        return read(null, work);
    }

    /** Runs one read unit (one handle, one consistent snapshot) on the routed pool. */
    public <T> T read(String consistencyToken, Function<Handle, T> work) {
        if (route == Route.PRIMARY || replica == null) {
            return onPrimary(work);
        }
        if (route == Route.REPLICA) {
            // the break mode: the token is ignored on purpose — every routed read
            // gets the replica's recent past, whatever the caller just did
            return onReplica(work);
        }
        if (consistencyToken == null || consistencyToken.isBlank()) {
            return onReplica(work);
        }
        if (!LSN.matcher(consistencyToken.trim()).matches()) {
            // a token we can't compare is a freshness claim we can't verify —
            // honor the claim conservatively rather than guessing on the replica
            return onPrimary(work);
        }
        return onReplicaIfCaughtUp(consistencyToken.trim(), work);
    }

    /**
     * The write side's half of RYW: the primary's WAL position, read AFTER the
     * settling transaction committed. WAL is one ordered timeline, so a position
     * observed after commit is necessarily >= the commit record's position —
     * reading it inside the transaction would race the commit record itself.
     */
    public String mintToken() {
        if (replica == null) {
            return null; // no replica, no staleness, nothing to promise
        }
        return primary.withHandle(handle ->
                handle.createQuery("select pg_current_wal_lsn()::text").mapTo(String.class).one());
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

    private <T> T onReplicaIfCaughtUp(String token, Function<Handle, T> work) {
        // check and read on the SAME handle: replay only moves forward, so once
        // this connection has seen the position, the read behind it is safe
        Optional<T> onReplica;
        try {
            onReplica = replica.withHandle(handle -> {
                Boolean caughtUp = handle.createQuery(
                                "select pg_last_wal_replay_lsn() >= cast(:lsn as pg_lsn)")
                        .bind("lsn", token)
                        .mapTo(Boolean.class).one();
                if (!Boolean.TRUE.equals(caughtUp)) {
                    return Optional.<T>empty();
                }
                metrics.increment("db_reads_total", "pool", "replica");
                // routed reads return a model or throw — never null, so of() is safe
                return Optional.of(work.apply(handle));
            });
        } catch (ConnectionException e) {
            metrics.increment("replica_fallback_total");
            log.warn("replica unavailable, read falling back to primary: {}", e.getMessage());
            return onPrimary(work);
        }
        if (onReplica.isPresent()) {
            return onReplica.get();
        }
        // the replica hasn't replayed the caller's own write yet — the RYW tax:
        // this one read pays a primary trip instead of serving a wrong answer
        metrics.increment("ryw_behind_reads_total");
        return onPrimary(work);
    }
}
