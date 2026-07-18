package com.rockthecode.ticketing;

import com.rockthecode.ticketing.bootstrap.CompositionRoot;
import com.rockthecode.ticketing.config.AppConfig;
import com.rockthecode.ticketing.config.InvalidConfigException;
import com.rockthecode.ticketing.http.CorrelationId;
import com.rockthecode.ticketing.http.ErrorMapper;
import com.rockthecode.ticketing.metrics.HttpMetrics;
import com.rockthecode.ticketing.ops.RequestTracker;
import com.rockthecode.ticketing.ops.ShutdownInProgressException;
import io.javalin.Javalin;
import io.javalin.json.JavalinJackson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;

/**
 * Entry point. Boot sequence: load + validate the config file -> build the object
 * graph (pool, migrations, wiring) -> start HTTP -> install the graceful-shutdown
 * hook. Any boot failure logs a clear message and exits non-zero.
 *
 * Usage: ticketing [config-file]   (default: config/application.properties)
 */
public final class App {

    private static final Logger log = LoggerFactory.getLogger(App.class);
    private static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(10);

    public static final String DEFAULT_CONFIG_PATH = "config/application.properties";

    public static void main(String[] args) {
        Path configPath = Path.of(args.length > 0 ? args[0] : DEFAULT_CONFIG_PATH);
        AppConfig config;
        try {
            config = AppConfig.load(configPath);
        } catch (InvalidConfigException e) {
            e.errors().forEach(error -> log.error("config error: {}", error));
            log.error("refusing to start with invalid configuration in {} ({} problem(s))",
                    configPath.toAbsolutePath(), e.errors().size());
            System.exit(1);
            return;
        }
        applyLogLevel(config.logLevel());
        log.info("starting with config from {}: {}", configPath, config.describe());

        CompositionRoot root;
        try {
            root = CompositionRoot.create(config);
        } catch (Exception e) {
            log.error("failed to initialize — is the database reachable at {}?", config.dbUrl(), e);
            System.exit(1);
            return;
        }

        Javalin server = buildServer(root);
        Runtime.getRuntime()
                .addShutdownHook(new Thread(() -> shutdown(server, root), "shutdown-hook"));
        server.start(config.httpPort());
        root.startBackgroundWork();
        log.info("ticketing service listening on port {}", config.httpPort());
    }

    /**
     * Builds the fully wired (but not yet started) HTTP server.
     * Public so integration tests can run the exact same route/filter/error setup.
     */
    public static Javalin buildServer(CompositionRoot root) {
        RequestTracker tracker = root.requestTracker();

        Javalin server = Javalin.create(cfg -> {
            cfg.showJavalinBanner = false;
            // why: one virtual thread per request — blocking JDBC calls don't pin a
            // platform-thread pool, and thread-local things like the MDC just work.
            cfg.useVirtualThreads = true;
            cfg.jsonMapper(new JavalinJackson(root.objectMapper(), true));
            // the demo storefront: one static page, no build step — view-source is the code
            cfg.staticFiles.add("/public");
        });

        // Filter order matters and is explicit: correlation id first (so every later
        // log line carries it), then request metrics, then the in-flight tracker.
        CorrelationId.install(server);
        HttpMetrics.install(server, root.metrics());
        server.before(ctx -> {
            if (tracker.isDraining() && !isOpsPath(ctx.path())) {
                throw new ShutdownInProgressException();
            }
            tracker.begin();
            ctx.attribute("request.tracked", Boolean.TRUE);
        });
        server.after(ctx -> {
            if (ctx.attribute("request.tracked") != null) {
                tracker.end();
            }
            // tenant attribution (S11) is request-scoped; don't leak it to the next request
            org.slf4j.MDC.remove("tenant");
        });

        // Ops endpoints are unversioned on purpose: their consumer is the
        // infrastructure (load balancer, orchestrator), not an API client, and that
        // contract doesn't evolve with the product API.
        server.get("/health", root.healthController()::health);
        server.get("/ready", root.healthController()::ready);
        // why: /metrics renders from MEMORY only — a scrape must never borrow the
        // resources it reports on, or the dashboard goes blind exactly under saturation
        server.get("/metrics", ctx -> ctx
                .contentType("text/plain; version=0.0.4; charset=utf-8")
                .result(root.metrics().render()));

        // The consumer-facing API lives under /v1 — the version is part of the
        // contract, promised in the path where no client can consume it by accident.
        server.post("/v1/auth/login", root.authController()::login);
        server.get("/v1/auth/me", root.authController()::me);
        server.get("/v1/events", root.eventController()::list);
        server.get("/v1/events/{id}", root.eventController()::detail);
        server.get("/v1/events/{id}/availability", root.eventController()::availability);
        server.post("/v1/events/{id}/bookings", root.bookingController()::create);   // auth required
        server.post("/v1/events/{id}/holds", root.holdController()::create);         // auth required
        server.post("/v1/holds/{id}/confirm", root.holdController()::confirm);       // auth required
        server.delete("/v1/holds/{id}", root.holdController()::release);             // auth required
        server.get("/v1/me/bookings", root.bookingController()::myBookings);         // auth required
        server.get("/v1/organizers/{id}/events", root.organizerController()::listEvents);

        ErrorMapper.install(server);
        return server;
    }

    private static boolean isOpsPath(String path) {
        // /metrics stays up through a drain — shutdown is exactly when you're watching
        return path.equals("/health") || path.equals("/ready") || path.equals("/metrics");
    }

    // why: log.level lives in the config file, which logback can't read on its own —
    // so the validated level is pushed onto the root logger here, right after load.
    private static void applyLogLevel(String level) {
        ch.qos.logback.classic.Logger root = (ch.qos.logback.classic.Logger)
                LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        root.setLevel(ch.qos.logback.classic.Level.toLevel(level));
    }

    /**
     * Graceful shutdown, in the open: flip readiness to 503 (so a load balancer stops
     * sending traffic), refuse new work, wait for in-flight requests to finish, then
     * stop the server and close the pool. Every step is logged.
     */
    private static void shutdown(Javalin server, CompositionRoot root) {
        RequestTracker tracker = root.requestTracker();
        log.info("shutdown signal received: draining {} in-flight request(s), refusing new work",
                tracker.inFlight());
        tracker.startDraining();

        boolean drained = tracker.awaitQuiescence(DRAIN_TIMEOUT);
        if (drained) {
            log.info("drain complete: 0 requests in flight");
        } else {
            log.warn("drain timed out after {}s: {} request(s) still in flight",
                    DRAIN_TIMEOUT.toSeconds(), tracker.inFlight());
        }

        server.stop();
        log.info("http server stopped");
        root.close();
        log.info("shutdown complete");
    }
}
