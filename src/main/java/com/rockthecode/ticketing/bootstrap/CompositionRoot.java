package com.rockthecode.ticketing.bootstrap;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.rockthecode.ticketing.auth.BearerAuth;
import com.rockthecode.ticketing.background.OutboxWorker;
import com.rockthecode.ticketing.background.Sweeper;
import com.rockthecode.ticketing.cache.CacheClient;
import com.rockthecode.ticketing.auth.SessionStore;
import com.rockthecode.ticketing.config.AppConfig;
import com.rockthecode.ticketing.db.ReadRouter;
import com.rockthecode.ticketing.idempotency.DbIdempotencyStore;
import com.rockthecode.ticketing.idempotency.IdempotencyStore;
import com.rockthecode.ticketing.metrics.Metrics;
import com.rockthecode.ticketing.metrics.QueueGauges;
import com.rockthecode.ticketing.http.AuthController;
import com.rockthecode.ticketing.http.BookingController;
import com.rockthecode.ticketing.http.EventController;
import com.rockthecode.ticketing.http.HoldController;
import com.rockthecode.ticketing.http.OrganizerController;
import com.rockthecode.ticketing.ops.HealthController;
import com.rockthecode.ticketing.ops.RequestTracker;
import com.rockthecode.ticketing.payment.PaymentGateway;
import com.rockthecode.ticketing.repository.BookingRepository;
import com.rockthecode.ticketing.repository.CustomerRepository;
import com.rockthecode.ticketing.repository.EventRepository;
import com.rockthecode.ticketing.repository.HoldRepository;
import com.rockthecode.ticketing.repository.OrganizerRepository;
import com.rockthecode.ticketing.repository.OutboxRepository;
import com.rockthecode.ticketing.repository.PartnerRepository;
import com.rockthecode.ticketing.repository.PaymentRepository;
import com.rockthecode.ticketing.repository.SeatRepository;
import com.rockthecode.ticketing.repository.SessionRepository;
import com.rockthecode.ticketing.repository.SectionRepository;
import com.rockthecode.ticketing.service.BookingService;
import com.rockthecode.ticketing.service.EventService;
import com.rockthecode.ticketing.service.HoldService;
import com.rockthecode.ticketing.service.WebhookDeliveryService;
import com.rockthecode.ticketing.tenancy.TenantDatasources;
import com.rockthecode.ticketing.tenancy.TenantDirectory;
import com.rockthecode.ticketing.tenancy.TenantThrottle;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.jdbi.v3.core.Jdbi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The composition root: the ONE place where the object graph is wired, by hand.
 * No DI container, no classpath scanning, no reflection — construction order is
 * the dependency graph, readable top to bottom:
 *
 *   config -> pool -> migrations -> jdbi -> repositories -> services -> controllers
 *
 * If constructing the pool fails (DB unreachable), this throws and the app exits
 * non-zero at boot instead of limping into runtime 500s.
 */
public final class CompositionRoot implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(CompositionRoot.class);

    private final HikariDataSource dataSource;
    private final HikariDataSource replicaDataSource; // null when no replica configured
    private final Jdbi jdbi;
    private final ReadRouter readRouter;
    private final CacheClient cacheClient;
    private final TenantDatasources tenantDatasources;
    private final Metrics metrics;
    private final ObjectMapper objectMapper;
    private final RequestTracker requestTracker;
    private final SessionStore sessionStore;
    private final AuthController authController;
    private final EventController eventController;
    private final BookingController bookingController;
    private final HoldController holdController;
    private final Sweeper sweeper;
    private final OutboxWorker outboxWorker;
    private final OrganizerController organizerController;
    private final HealthController healthController;

    public static CompositionRoot create(AppConfig config) {
        // --- infrastructure ---
        HikariDataSource dataSource = createPool(config);
        migrate(dataSource);
        Jdbi jdbi = Jdbi.create(dataSource);
        Metrics metrics = createMetrics(dataSource, config);

        // the read side (S9): a second, read-only pool against the streaming
        // replica, and the router that decides which database answers each read
        HikariDataSource replicaDataSource = createReplicaPool(config);
        Jdbi replicaJdbi = replicaDataSource == null ? null : Jdbi.create(replicaDataSource);
        if (replicaDataSource != null) {
            addReplicaPoolGauges(metrics, replicaDataSource);
        }
        ReadRouter readRouter = new ReadRouter(jdbi, replicaJdbi,
                ReadRouter.Route.valueOf(config.readsRoute().toUpperCase()), metrics);
        // the cache (S10): null url = disabled = every read misses through
        CacheClient cacheClient = new CacheClient(config.cacheUrl(), config.cacheTtlSeconds(), metrics);
        // tenancy (S11): who does each request belong to? Attribution before isolation —
        // and, for EXTRACTED tenants (tenant.route.*), their own database entirely.
        TenantDirectory tenantDirectory = new TenantDirectory(readRouter, metrics);
        TenantDatasources tenantDatasources = new TenantDatasources(jdbi, tenantDirectory,
                config.tenantRoutes(), config.dbUser(), config.dbPassword(), config.dbConnectionTimeoutMs());
        TenantThrottle tenantThrottle = new TenantThrottle(tenantDirectory, metrics, config.tenantMaxRps());
        ObjectMapper objectMapper = createObjectMapper();
        RequestTracker requestTracker = new RequestTracker();
        PaymentGateway paymentGateway =
                new PaymentGateway(config.paymentBaseUrl(), config.paymentTimeoutMs(), objectMapper);

        // --- repositories (SQL only; no transaction management) ---
        EventRepository eventRepository = new EventRepository();
        SeatRepository seatRepository = new SeatRepository();
        SectionRepository sectionRepository = new SectionRepository();
        BookingRepository bookingRepository = new BookingRepository();
        PaymentRepository paymentRepository = new PaymentRepository();
        CustomerRepository customerRepository = new CustomerRepository();
        OrganizerRepository organizerRepository = new OrganizerRepository();
        PartnerRepository partnerRepository = new PartnerRepository();
        HoldRepository holdRepository = new HoldRepository();
        OutboxRepository outboxRepository = new OutboxRepository();
        SessionRepository sessionRepository = new SessionRepository();

        // sessions live behind the app tier (V11) — any replica serves any customer,
        // and a deploy no longer logs anyone out
        SessionStore sessionStore = new SessionStore(jdbi, sessionRepository);
        // one Authorization header, two auth models: sessions for humans, tokens for partners
        BearerAuth bearerAuth = new BearerAuth(sessionStore, jdbi, partnerRepository);
        IdempotencyStore idempotencyStore = new DbIdempotencyStore();

        // --- services (own the transaction boundaries) ---
        EventService eventService = new EventService(readRouter, cacheClient, objectMapper, tenantDatasources,
                eventRepository, seatRepository, sectionRepository, organizerRepository);
        var claimIsolation =
                org.jdbi.v3.core.transaction.TransactionIsolationLevel.valueOf(config.bookingIsolationLevel());
        BookingService bookingService = new BookingService(jdbi, readRouter, cacheClient, tenantDatasources,
                eventRepository, seatRepository,
                sectionRepository, bookingRepository, paymentRepository, holdRepository, outboxRepository,
                paymentGateway,
                claimIsolation, idempotencyStore, objectMapper,
                // a duplicate must outwait the original's worst case at the gateway
                config.paymentTimeoutMs() + 1_000);
        HoldService holdService = new HoldService(jdbi, cacheClient, readRouter, tenantDatasources,
                eventRepository, seatRepository,
                sectionRepository, holdRepository, claimIsolation,
                java.time.Duration.ofSeconds(config.holdsTtlSeconds()), config.sweeperBatchSize());
        WebhookDeliveryService webhookDelivery = new WebhookDeliveryService(tenantDatasources, outboxRepository, metrics,
                config.sweeperBatchSize(), config.outboxRetryBaseMs(), config.outboxMaxAttempts());

        // --- the second clock: background work, built where you can see it ---
        QueueGauges queueGauges = new QueueGauges(tenantDatasources, outboxRepository, holdRepository,
                bookingRepository, metrics);
        Sweeper sweeper = new Sweeper(holdService, bookingService, sessionStore, metrics, queueGauges,
                config.sweeperIntervalMs(), config.sweeperReconcileAfterMs(), config.sweeperBatchSize());
        OutboxWorker outboxWorker = new OutboxWorker(webhookDelivery, metrics, config.outboxPollIntervalMs());

        // --- http handlers ---
        AuthController authController =
                new AuthController(jdbi, customerRepository, sessionStore, bearerAuth, objectMapper);
        EventController eventController = new EventController(eventService, tenantThrottle);
        BookingController bookingController =
                new BookingController(bookingService, bearerAuth, readRouter, tenantThrottle, objectMapper);
        HoldController holdController =
                new HoldController(holdService, bookingService, bearerAuth, readRouter, tenantThrottle, objectMapper);
        OrganizerController organizerController = new OrganizerController(eventService);
        HealthController healthController = new HealthController(dataSource, requestTracker);

        return new CompositionRoot(dataSource, replicaDataSource, jdbi, readRouter, cacheClient,
                tenantDatasources, metrics,
                objectMapper, requestTracker, sessionStore,
                authController, eventController, bookingController, holdController,
                organizerController, healthController, sweeper, outboxWorker);
    }

    /**
     * The replica pool: same shape as the primary's, with two deliberate
     * differences. It is read-only (a write that sneaks through the router dies
     * loudly instead of silently landing on a database that would reject it
     * anyway), and it does NOT fail boot when the replica is unreachable — the
     * replica is capacity, not a dependency, and the app must come up without it.
     */
    private static HikariDataSource createReplicaPool(AppConfig config) {
        if (config.replicaUrl() == null) {
            return null;
        }
        HikariConfig hikari = new HikariConfig();
        hikari.setPoolName("ticketing-db-replica");
        hikari.setJdbcUrl(config.replicaUrl());
        hikari.setUsername(config.dbUser());
        hikari.setPassword(config.dbPassword());
        hikari.setMaximumPoolSize(config.replicaPoolSize());
        hikari.setMinimumIdle(config.replicaPoolSize());
        hikari.setConnectionTimeout(config.dbConnectionTimeoutMs());
        hikari.setValidationTimeout(config.dbValidationTimeoutMs());
        hikari.setReadOnly(true);
        hikari.setInitializationFailTimeout(-1); // boot without the replica; see javadoc
        HikariDataSource dataSource = new HikariDataSource(hikari);
        log.info("replica connection pool started: poolSize={}, url={}",
                config.replicaPoolSize(), config.replicaUrl());
        return dataSource;
    }

    private static void addReplicaPoolGauges(Metrics metrics, HikariDataSource replica) {
        metrics.describe("db_replica_pool_connections", "Pooled replica connections by state");
        metrics.gauge("db_replica_pool_connections",
                () -> replica.getHikariPoolMXBean().getActiveConnections(), "state", "active");
        metrics.gauge("db_replica_pool_connections",
                () -> replica.getHikariPoolMXBean().getIdleConnections(), "state", "idle");
        metrics.describe("db_replica_pool_waiting_threads",
                "Requests parked waiting for a replica connection");
        metrics.gauge("db_replica_pool_waiting_threads",
                () -> replica.getHikariPoolMXBean().getThreadsAwaitingConnection());
    }

    /**
     * The registry plus the gauges that are free to read: the pool's own live
     * counters (via Hikari's MXBean — a supplier call, no query). Saturation lives
     * here: active pinned at max + waiting > 0 IS the "everything is slow" smoking gun.
     */
    private static Metrics createMetrics(HikariDataSource dataSource, AppConfig config) {
        Metrics metrics = new Metrics();
        metrics.describe("db_pool_connections", "Pooled DB connections by state");
        metrics.gauge("db_pool_connections",
                () -> dataSource.getHikariPoolMXBean().getActiveConnections(), "state", "active");
        metrics.gauge("db_pool_connections",
                () -> dataSource.getHikariPoolMXBean().getIdleConnections(), "state", "idle");
        metrics.describe("db_pool_waiting_threads", "Requests parked waiting for a pooled connection");
        metrics.gauge("db_pool_waiting_threads",
                () -> dataSource.getHikariPoolMXBean().getThreadsAwaitingConnection());
        metrics.describe("db_pool_max_connections", "Configured pool ceiling (db.pool-size)");
        metrics.gauge("db_pool_max_connections", config::dbPoolSize);
        return metrics;
    }

    private static HikariDataSource createPool(AppConfig config) {
        HikariConfig hikari = new HikariConfig();
        hikari.setPoolName("ticketing-db");
        hikari.setJdbcUrl(config.dbUrl());
        hikari.setUsername(config.dbUser());
        hikari.setPassword(config.dbPassword());
        hikari.setMaximumPoolSize(config.dbPoolSize());
        // why: fixed-size pool (min == max) — predictable behavior under load beats
        // saving a few idle connections.
        hikari.setMinimumIdle(config.dbPoolSize());
        hikari.setConnectionTimeout(config.dbConnectionTimeoutMs());
        hikari.setValidationTimeout(config.dbValidationTimeoutMs());
        // why: fail fast at boot if the DB is unreachable rather than starting broken.
        hikari.setInitializationFailTimeout(config.dbConnectionTimeoutMs());

        HikariDataSource dataSource = new HikariDataSource(hikari);
        log.info("connection pool started: poolSize={}, connectionTimeoutMs={}, validationTimeoutMs={}, url={}",
                config.dbPoolSize(), config.dbConnectionTimeoutMs(), config.dbValidationTimeoutMs(), config.dbUrl());
        return dataSource;
    }

    private static void migrate(HikariDataSource dataSource) {
        MigrateResult result = Flyway.configure()
                .dataSource(dataSource)
                .load()
                .migrate();
        log.info("flyway migrations applied: {} (schema version {})",
                result.migrationsExecuted, result.targetSchemaVersion);
    }

    private static ObjectMapper createObjectMapper() {
        return new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                // why: unknown request fields are ignored, not 500s — lenient reads, strict writes.
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    private CompositionRoot(HikariDataSource dataSource, HikariDataSource replicaDataSource,
                            Jdbi jdbi, ReadRouter readRouter, CacheClient cacheClient,
                            TenantDatasources tenantDatasources,
                            Metrics metrics, ObjectMapper objectMapper,
                            RequestTracker requestTracker, SessionStore sessionStore,
                            AuthController authController, EventController eventController,
                            BookingController bookingController, HoldController holdController,
                            OrganizerController organizerController,
                            HealthController healthController, Sweeper sweeper, OutboxWorker outboxWorker) {
        this.dataSource = dataSource;
        this.replicaDataSource = replicaDataSource;
        this.jdbi = jdbi;
        this.readRouter = readRouter;
        this.cacheClient = cacheClient;
        this.tenantDatasources = tenantDatasources;
        this.metrics = metrics;
        this.objectMapper = objectMapper;
        this.requestTracker = requestTracker;
        this.sessionStore = sessionStore;
        this.authController = authController;
        this.eventController = eventController;
        this.bookingController = bookingController;
        this.holdController = holdController;
        this.sweeper = sweeper;
        this.outboxWorker = outboxWorker;
        this.organizerController = organizerController;
        this.healthController = healthController;
    }

    public SessionStore sessionStore() {
        return sessionStore;
    }

    public AuthController authController() {
        return authController;
    }

    public Jdbi jdbi() {
        return jdbi;
    }

    public ReadRouter readRouter() {
        return readRouter;
    }

    public CacheClient cacheClient() {
        return cacheClient;
    }

    public TenantDatasources tenantDatasources() {
        return tenantDatasources;
    }

    public Metrics metrics() {
        return metrics;
    }

    public ObjectMapper objectMapper() {
        return objectMapper;
    }

    public RequestTracker requestTracker() {
        return requestTracker;
    }

    public EventController eventController() {
        return eventController;
    }

    public BookingController bookingController() {
        return bookingController;
    }

    public HoldController holdController() {
        return holdController;
    }

    public Sweeper sweeper() {
        return sweeper;
    }

    public OutboxWorker outboxWorker() {
        return outboxWorker;
    }

    /** Starts the second clock. Called by main(), NOT by tests — tests drive runOnce(). */
    public void startBackgroundWork() {
        sweeper.start();
        outboxWorker.start();
    }

    public OrganizerController organizerController() {
        return organizerController;
    }

    public HealthController healthController() {
        return healthController;
    }

    @Override
    public void close() {
        sweeper.stop();
        outboxWorker.stop();
        cacheClient.close();
        tenantDatasources.close();
        if (replicaDataSource != null) {
            replicaDataSource.close();
        }
        dataSource.close();
        log.info("connection pool closed");
    }
}
