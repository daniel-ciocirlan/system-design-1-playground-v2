package com.rockthecode.ticketing.bootstrap;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.rockthecode.ticketing.auth.BearerAuth;
import com.rockthecode.ticketing.auth.SessionStore;
import com.rockthecode.ticketing.config.AppConfig;
import com.rockthecode.ticketing.idempotency.DbIdempotencyStore;
import com.rockthecode.ticketing.idempotency.IdempotencyStore;
import com.rockthecode.ticketing.idempotency.InMemoryIdempotencyStore;
import com.rockthecode.ticketing.http.AuthController;
import com.rockthecode.ticketing.http.BookingController;
import com.rockthecode.ticketing.http.EventController;
import com.rockthecode.ticketing.http.OrganizerController;
import com.rockthecode.ticketing.ops.HealthController;
import com.rockthecode.ticketing.ops.RequestTracker;
import com.rockthecode.ticketing.payment.PaymentGateway;
import com.rockthecode.ticketing.repository.BookingRepository;
import com.rockthecode.ticketing.repository.CustomerRepository;
import com.rockthecode.ticketing.repository.EventRepository;
import com.rockthecode.ticketing.repository.OrganizerRepository;
import com.rockthecode.ticketing.repository.PartnerRepository;
import com.rockthecode.ticketing.repository.PaymentRepository;
import com.rockthecode.ticketing.repository.SeatRepository;
import com.rockthecode.ticketing.repository.SectionRepository;
import com.rockthecode.ticketing.service.BookingService;
import com.rockthecode.ticketing.service.EventService;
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
    private final Jdbi jdbi;
    private final ObjectMapper objectMapper;
    private final RequestTracker requestTracker;
    private final SessionStore sessionStore;
    private final AuthController authController;
    private final EventController eventController;
    private final BookingController bookingController;
    private final OrganizerController organizerController;
    private final HealthController healthController;

    public static CompositionRoot create(AppConfig config) {
        // --- infrastructure ---
        HikariDataSource dataSource = createPool(config);
        migrate(dataSource);
        Jdbi jdbi = Jdbi.create(dataSource);
        ObjectMapper objectMapper = createObjectMapper();
        RequestTracker requestTracker = new RequestTracker();
        SessionStore sessionStore = new SessionStore();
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

        // one Authorization header, two auth models: sessions for humans, tokens for partners
        BearerAuth bearerAuth = new BearerAuth(sessionStore, jdbi, partnerRepository);
        IdempotencyStore idempotencyStore = "memory".equals(config.idempotencyStore())
                ? new InMemoryIdempotencyStore()
                : new DbIdempotencyStore();

        // --- services (own the transaction boundaries) ---
        EventService eventService =
                new EventService(jdbi, eventRepository, seatRepository, sectionRepository, organizerRepository);
        BookingService bookingService = new BookingService(jdbi, eventRepository, seatRepository,
                sectionRepository, bookingRepository, paymentRepository, paymentGateway,
                org.jdbi.v3.core.transaction.TransactionIsolationLevel.valueOf(config.bookingIsolationLevel()),
                idempotencyStore, objectMapper,
                // a duplicate must outwait the original's worst case at the gateway
                config.paymentTimeoutMs() + 1_000);

        // --- http handlers ---
        AuthController authController =
                new AuthController(jdbi, customerRepository, sessionStore, bearerAuth, objectMapper);
        EventController eventController = new EventController(eventService);
        BookingController bookingController =
                new BookingController(bookingService, bearerAuth, objectMapper);
        OrganizerController organizerController = new OrganizerController(eventService);
        HealthController healthController = new HealthController(dataSource, requestTracker);

        return new CompositionRoot(dataSource, jdbi, objectMapper, requestTracker, sessionStore,
                authController, eventController, bookingController, organizerController, healthController);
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

    private CompositionRoot(HikariDataSource dataSource, Jdbi jdbi, ObjectMapper objectMapper,
                            RequestTracker requestTracker, SessionStore sessionStore,
                            AuthController authController, EventController eventController,
                            BookingController bookingController, OrganizerController organizerController,
                            HealthController healthController) {
        this.dataSource = dataSource;
        this.jdbi = jdbi;
        this.objectMapper = objectMapper;
        this.requestTracker = requestTracker;
        this.sessionStore = sessionStore;
        this.authController = authController;
        this.eventController = eventController;
        this.bookingController = bookingController;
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

    public OrganizerController organizerController() {
        return organizerController;
    }

    public HealthController healthController() {
        return healthController;
    }

    @Override
    public void close() {
        dataSource.close();
        log.info("connection pool closed");
    }
}
