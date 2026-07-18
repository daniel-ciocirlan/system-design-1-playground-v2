package com.rockthecode.ticketing.tenancy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The tenant -> datasource routing table, in the open. An EXTRACTED tenant
 * (one row in tenant.route.*) has its own database: every event-scoped
 * operation on its data — reads, claims, settles, holds, sweeps — runs there.
 * Everyone else shares the shared plane exactly as before.
 *
 * Two planes, one rule:
 *  - the DATA plane splits per extracted tenant (their events, inventory,
 *    bookings, money);
 *  - the CONTROL plane stays shared: identity (customers, sessions, partner
 *    tokens) and the event DIRECTORY (which event belongs to whom — also how
 *    the cross-tenant catalog stays one query). References from a tenant's
 *    data to the shared plane (booking.customer_id) become SOFT on extraction:
 *    the migration drops those FKs, because a foreign key cannot cross a
 *    database. That trade is the price tag of this whole branch.
 *
 * A tenant database is a DEPENDENCY for its tenant, not an optimization
 * (contrast the S9 replica / S10 cache): a booking that cannot reach its
 * database must fail, never land somewhere else. So tenant pools fail fast
 * at boot and ride the same Flyway train as everyone (schema drift between
 * tenant databases is the ops burden line of the cost table).
 */
public final class TenantDatasources implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(TenantDatasources.class);
    // why small: each tenant DB has its own max_connections budget, and the
    // shared app tier multiplies this by replica count — 2 apps x 5 = 10
    private static final int TENANT_POOL_SIZE = 5;

    private final Jdbi shared;
    private final TenantDirectory directory;
    private final Map<Long, Jdbi> routed = new LinkedHashMap<>();
    private final List<HikariDataSource> pools = new ArrayList<>();
    private final List<Jdbi> all = new ArrayList<>();

    public TenantDatasources(Jdbi shared, TenantDirectory directory,
                             Map<Long, String> routes, String dbUser, String dbPassword,
                             long connectionTimeoutMs) {
        this.shared = shared;
        this.directory = directory;
        this.all.add(shared);
        for (Map.Entry<Long, String> route : routes.entrySet()) {
            HikariConfig hikari = new HikariConfig();
            hikari.setPoolName("ticketing-tenant-" + route.getKey());
            hikari.setJdbcUrl(route.getValue());
            hikari.setUsername(dbUser);
            hikari.setPassword(dbPassword);
            hikari.setMaximumPoolSize(TENANT_POOL_SIZE);
            hikari.setMinimumIdle(TENANT_POOL_SIZE);
            hikari.setConnectionTimeout(connectionTimeoutMs);
            hikari.setInitializationFailTimeout(connectionTimeoutMs); // load-bearing: fail fast
            HikariDataSource pool = new HikariDataSource(hikari);
            // the same migration train as the shared plane, at the same moment
            Flyway.configure().dataSource(pool).load().migrate();
            pools.add(pool);
            Jdbi jdbi = Jdbi.create(pool);
            routed.put(route.getKey(), jdbi);
            all.add(jdbi);
            log.info("tenant route: organizer {} -> {}", route.getKey(), route.getValue());
        }
    }

    /** The extracted tenant's database for this event, or null = shared plane. */
    public Jdbi forEvent(long eventId) {
        if (routed.isEmpty()) {
            return null; // zero extracted tenants = zero per-request overhead
        }
        Long organizer = directory.organizerOf(eventId);
        return organizer == null ? null : routed.get(organizer);
    }

    /** Every database that holds tenant data: the shared plane first, then each extracted tenant. */
    public List<Jdbi> all() {
        return List.copyOf(all);
    }

    /** The extracted tenants' databases only (for scatter-gather over "everywhere else"). */
    public List<Jdbi> extracted() {
        return List.copyOf(routed.values());
    }

    public Jdbi shared() {
        return shared;
    }

    /**
     * Which database owns this row? Splitting the data plane makes id-only
     * lookups (confirm hold 42) a probe across planes — the tax of extraction.
     * The shared plane is probed first (it is where ~all traffic lives); the
     * production door for this tax is tenant-scoped identifiers.
     */
    public Jdbi ownerOfRow(String table, long id) {
        if (routed.isEmpty()) {
            return shared;
        }
        for (Jdbi db : all) {
            boolean here = db.withHandle(handle -> handle
                    .createQuery("select exists(select 1 from " + table + " where id = :id)")
                    .bind("id", id).mapTo(Boolean.class).one());
            if (here) {
                return db;
            }
        }
        return shared; // unknown everywhere: let the NotFound surface on the shared plane
    }

    @Override
    public void close() {
        pools.forEach(HikariDataSource::close);
    }
}
