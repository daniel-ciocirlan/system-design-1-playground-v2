package com.rockthecode.ticketing;

import com.rockthecode.ticketing.db.ReadRouter;
import com.rockthecode.ticketing.domain.EventAvailability;
import com.rockthecode.ticketing.domain.SeatStatus;
import com.rockthecode.ticketing.metrics.Metrics;
import com.rockthecode.ticketing.repository.EventRepository;
import com.rockthecode.ticketing.repository.OrganizerRepository;
import com.rockthecode.ticketing.repository.SeatRepository;
import com.rockthecode.ticketing.repository.SectionRepository;
import com.rockthecode.ticketing.service.EventService;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.time.Duration;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The S9 physics, pinned against a REAL streaming pair: a second postgres
 * container follows the first over replication, with a deliberate
 * recovery_min_apply_delay so the replica deterministically serves the past.
 *
 * Three facts under test:
 *  1. route=replica serves a past that predates your own committed write;
 *  2. route=ryw + the write's token never does — the read lands wherever the
 *     answer is guaranteed current (and the "replica was behind" counter shows
 *     the primary trip that bought the guarantee);
 *  3. losing the replica costs headroom, not availability — routed reads fall
 *     back to the primary instead of failing.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ReadReplicaIT {

    // the replica's deliberate lag: long enough that an immediate read-after-write
    // always races ahead of replay, short enough that catch-up waits stay quick
    private static final String APPLY_DELAY = "1200ms";

    static Network network;
    static PostgreSQLContainer<?> primary;
    static GenericContainer<?> replica;
    static Jdbi primaryJdbi;
    static Jdbi replicaJdbi;

    @BeforeAll
    static void startPair() throws Exception {
        network = Network.newNetwork();
        primary = new PostgreSQLContainer<>("postgres:16")
                .withNetwork(network)
                .withNetworkAliases("primary")
                .withCommand("postgres", "-c", "wal_level=replica", "-c", "max_wal_senders=5");
        primary.start();
        // same moves as labs/s9/primary-init.sh, exec'd instead of init-scripted
        var setup = primary.execInContainer("bash", "-ec",
                "psql -U test -d test -c 'create role replicator with replication login' "
                        + "&& echo 'host replication replicator all trust' >> \"$PGDATA/pg_hba.conf\" "
                        + "&& psql -U test -d test -c 'select pg_reload_conf()'");
        if (setup.getExitCode() != 0) {
            fail("replication setup on primary failed: " + setup.getStderr());
        }
        Flyway.configure()
                .dataSource(primary.getJdbcUrl(), primary.getUsername(), primary.getPassword())
                .load().migrate();

        replica = new GenericContainer<>("postgres:16")
                .withNetwork(network)
                .withExposedPorts(5432)
                // the image entrypoint would initdb; we want a CLONE, run as postgres
                .withCreateContainerCmdModifier(cmd -> cmd.withUser("postgres"))
                .withCommand("bash", "-ec",
                        "pg_basebackup -h primary -U replicator -D /tmp/replica -Fp -Xs -R"
                                + " && chmod 700 /tmp/replica"
                                + " && exec postgres -D /tmp/replica -c hot_standby=on"
                                + " -c recovery_min_apply_delay=" + APPLY_DELAY)
                .waitingFor(Wait.forLogMessage(".*ready to accept read-only connections.*", 1)
                        .withStartupTimeout(Duration.ofSeconds(60)));
        replica.start();

        primaryJdbi = Jdbi.create(primary.getJdbcUrl(), primary.getUsername(), primary.getPassword());
        replicaJdbi = Jdbi.create(
                "jdbc:postgresql://" + replica.getHost() + ":" + replica.getMappedPort(5432) + "/"
                        + primary.getDatabaseName(),
                primary.getUsername(), primary.getPassword());
    }

    @AfterAll
    static void stopPair() {
        if (replica != null && replica.isRunning()) {
            replica.stop();
        }
        primary.stop();
        network.close();
    }

    @Test
    @Order(1)
    void aReplicaRoutedReadAfterAWriteServesThePast() throws Exception {
        Metrics metrics = new Metrics();
        ReadRouter router = new ReadRouter(primaryJdbi, replicaJdbi, ReadRouter.Route.REPLICA, metrics);
        EventService events = service(router);
        var seeded = Fixtures.smallEvent(primaryJdbi, 3, 2500);
        awaitReplicaCaughtUp(router);

        long soldSeat = seeded.seatIds().get(0);
        primaryJdbi.useHandle(h -> h.createUpdate("update seats set status = 'SOLD' where id = :id")
                .bind("id", soldSeat).execute());

        // committed on the primary — and the replica cheerfully denies it
        assertEquals(SeatStatus.AVAILABLE,
                seatStatus(events.getAvailability(seeded.eventId(), null), soldSeat),
                "the replica should still serve the pre-write past");

        // the past is bounded: once the delay elapses, the replica converges
        await("replica shows the sale", 5_000, () -> seatStatus(
                events.getAvailability(seeded.eventId(), null), soldSeat) == SeatStatus.SOLD);
    }

    @Test
    @Order(2)
    void aTokenCarryingRywReadNeverSeesAPastWithoutItsWrite() throws Exception {
        Metrics metrics = new Metrics();
        ReadRouter router = new ReadRouter(primaryJdbi, replicaJdbi, ReadRouter.Route.RYW, metrics);
        EventService events = service(router);
        var seeded = Fixtures.smallEvent(primaryJdbi, 3, 2500);
        awaitReplicaCaughtUp(router);

        long soldSeat = seeded.seatIds().get(0);
        primaryJdbi.useHandle(h -> h.createUpdate("update seats set status = 'SOLD' where id = :id")
                .bind("id", soldSeat).execute());
        String token = router.mintToken(); // what the write's response would carry

        // no token, no freshness claim: ryw serves the replica's past, by design
        assertEquals(SeatStatus.AVAILABLE,
                seatStatus(events.getAvailability(seeded.eventId(), null), soldSeat));

        // with the token, the read outruns the replica to the primary
        assertEquals(SeatStatus.SOLD,
                seatStatus(events.getAvailability(seeded.eventId(), token), soldSeat),
                "a token-carrying read must include the caller's own write");
        assertTrue(metrics.render().contains("ryw_behind_reads_total 1"),
                "the freshness guarantee should have cost exactly one primary trip");

        // once the replica has replayed past the token, the same read is served
        // there — the guarantee stops costing anything
        await("replica replays past the token", 10_000, () -> replicaJdbi.withHandle(h ->
                Boolean.TRUE.equals(h.createQuery("select pg_last_wal_replay_lsn() >= cast(:l as pg_lsn)")
                        .bind("l", token).mapTo(Boolean.class).one())));
        assertEquals(SeatStatus.SOLD,
                seatStatus(events.getAvailability(seeded.eventId(), token), soldSeat));
        assertTrue(metrics.render().contains("ryw_behind_reads_total 1"),
                "the caught-up replica serves the token read — still exactly one primary trip");
    }

    @Test
    @Order(3) // stops the replica — must run last
    void aDeadReplicaCostsHeadroomNotAvailability() {
        Metrics metrics = new Metrics();
        ReadRouter router = new ReadRouter(primaryJdbi, replicaJdbi, ReadRouter.Route.REPLICA, metrics);
        EventService events = service(router);
        var seeded = Fixtures.smallEvent(primaryJdbi, 2, 2500);

        replica.stop();

        EventAvailability availability = events.getAvailability(seeded.eventId(), null);
        assertEquals(2, availability.availableCapacity(),
                "with the replica gone, the read should still be answered (by the primary)");
        assertTrue(metrics.render().contains("replica_fallback_total 1"),
                "the fallback should be counted, not silent");
    }

    private static EventService service(ReadRouter router) {
        // cache disabled + no extracted tenants: this class tests the ROUTER's
        // freshness semantics alone
        Metrics metrics = new Metrics();
        return new EventService(router,
                new com.rockthecode.ticketing.cache.CacheClient(null, 30, metrics),
                new com.fasterxml.jackson.databind.ObjectMapper(),
                new com.rockthecode.ticketing.tenancy.TenantDatasources(primaryJdbi,
                        new com.rockthecode.ticketing.tenancy.TenantDirectory(router, metrics),
                        java.util.Map.of(), "", "", 1_000),
                new EventRepository(), new SeatRepository(),
                new SectionRepository(), new OrganizerRepository());
    }

    private static SeatStatus seatStatus(EventAvailability availability, long seatId) {
        return availability.sections().stream()
                .flatMap(section -> section.rows().stream())
                .flatMap(row -> row.seats().stream())
                .filter(seat -> seat.id() == seatId)
                .findFirst().orElseThrow()
                .status();
    }

    /** Blocks until the replica has replayed everything the primary has written so far. */
    private static void awaitReplicaCaughtUp(ReadRouter router) throws InterruptedException {
        String lsn = router.mintToken();
        await("replica catches up to " + lsn, 10_000, () -> replicaJdbi.withHandle(h ->
                Boolean.TRUE.equals(h.createQuery("select pg_last_wal_replay_lsn() >= cast(:l as pg_lsn)")
                        .bind("l", lsn).mapTo(Boolean.class).one())));
    }

    private static void await(String what, long timeoutMs, BooleanSupplier condition)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail("timed out waiting for: " + what);
            }
            Thread.sleep(100);
        }
    }
}
