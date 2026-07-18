package com.rockthecode.ticketing.config;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * All runtime configuration, read from a properties file and validated at boot.
 * A misconfigured process must die immediately with a clear message instead of
 * limping into runtime 500s — see {@link #load(Path)}.
 */
public record AppConfig(
        String dbUrl,
        String dbUser,
        String dbPassword,
        int dbPoolSize,
        long dbConnectionTimeoutMs,
        long dbValidationTimeoutMs,
        String replicaUrl,
        int replicaPoolSize,
        String readsRoute,
        String cacheUrl,
        int cacheTtlSeconds,
        Map<Long, String> tenantRoutes,
        int tenantMaxRps,
        int httpPort,
        String logLevel,
        String paymentBaseUrl,
        long paymentTimeoutMs,
        String bookingIsolationLevel,
        int holdsTtlSeconds,
        long sweeperIntervalMs,
        int sweeperBatchSize,
        long sweeperReconcileAfterMs,
        long outboxPollIntervalMs,
        long outboxRetryBaseMs,
        int outboxMaxAttempts
) {

    private static final Set<String> LOG_LEVELS = Set.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR");
    private static final Set<String> READS_ROUTES = Set.of("primary", "replica", "ryw");
    private static final Set<String> ISOLATION_LEVELS =
            Set.of("READ_COMMITTED", "REPEATABLE_READ", "SERIALIZABLE");

    /** Reads and validates the config file. Any problem is fatal. */
    public static AppConfig load(Path path) {
        if (!Files.isReadable(path)) {
            throw new InvalidConfigException(List.of(
                    "config file not found or unreadable: " + path.toAbsolutePath()));
        }
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(path)) {
            properties.load(reader);
        } catch (IOException e) {
            throw new InvalidConfigException(List.of(
                    "failed to read config file " + path.toAbsolutePath() + ": " + e.getMessage()));
        }
        return fromProperties(properties);
    }

    /**
     * Validates every setting. Collects ALL problems before failing, so an operator
     * fixes the whole file in one pass instead of playing whack-a-mole with one
     * error per restart.
     */
    public static AppConfig fromProperties(Properties properties) {
        List<String> errors = new ArrayList<>();

        String dbUrl = required(properties, "db.url", errors);
        String dbUser = required(properties, "db.user", errors);
        String dbPassword = required(properties, "db.password", errors);
        if (dbUrl != null && !dbUrl.startsWith("jdbc:postgresql:")) {
            errors.add("db.url must be a jdbc:postgresql: URL, got '" + dbUrl + "'");
        }

        int dbPoolSize = intProp(properties, "db.pool-size", 10, 1, 100, errors);
        long connectionTimeoutMs = longProp(properties, "db.connection-timeout-ms", 5_000, 250, 60_000, errors);
        long validationTimeoutMs = longProp(properties, "db.validation-timeout-ms", 1_000, 250, 10_000, errors);
        if (validationTimeoutMs > connectionTimeoutMs) {
            errors.add("db.validation-timeout-ms (" + validationTimeoutMs
                    + ") must not exceed db.connection-timeout-ms (" + connectionTimeoutMs + ")");
        }

        // the read replica (S9): optional — absent means every read runs on the primary
        String replicaUrl = properties.getProperty("db.replica-url");
        replicaUrl = (replicaUrl == null || replicaUrl.isBlank()) ? null : replicaUrl.trim();
        if (replicaUrl != null && !replicaUrl.startsWith("jdbc:postgresql:")) {
            errors.add("db.replica-url must be a jdbc:postgresql: URL, got '" + replicaUrl + "'");
        }
        int replicaPoolSize = intProp(properties, "db.replica-pool-size", 10, 1, 100, errors);
        String readsRoute = properties.getProperty("reads.route", "primary").trim().toLowerCase();
        if (!READS_ROUTES.contains(readsRoute)) {
            errors.add("reads.route must be one of " + READS_ROUTES + ", got '" + readsRoute + "'");
        } else if (!"primary".equals(readsRoute) && replicaUrl == null) {
            errors.add("reads.route=" + readsRoute + " needs db.replica-url to be set");
        }

        // the cache (S10): optional — absent means every read is a miss-through
        String cacheUrl = properties.getProperty("cache.url");
        cacheUrl = (cacheUrl == null || cacheUrl.isBlank()) ? null : cacheUrl.trim();
        if (cacheUrl != null && !cacheUrl.startsWith("redis://")) {
            errors.add("cache.url must be a redis:// URL, got '" + cacheUrl + "'");
        }
        int cacheTtlSeconds = intProp(properties, "cache.ttl-seconds", 30, 1, 3_600, errors);

        // tenant routing (S11): tenant.route.<organizerId> = jdbc url of that
        // tenant's own database. Empty map = every tenant lives on the shared
        // plane; extraction is an OPERATION (labs/s11/migrate_tenant.sh), not a
        // code state, so the table normally has zero rows.
        Map<Long, String> tenantRoutes = new LinkedHashMap<>();
        for (String key : properties.stringPropertyNames()) {
            if (!key.startsWith("tenant.route.")) {
                continue;
            }
            String suffix = key.substring("tenant.route.".length());
            String url = properties.getProperty(key).trim();
            try {
                long organizerId = Long.parseLong(suffix);
                if (!url.startsWith("jdbc:postgresql:")) {
                    errors.add(key + " must be a jdbc:postgresql: URL, got '" + url + "'");
                } else {
                    tenantRoutes.put(organizerId, url);
                }
            } catch (NumberFormatException e) {
                errors.add(key + ": '" + suffix + "' is not an organizer id");
            }
        }

        // per-tenant admission control (S11): the sustained event-scoped request
        // RATE any single tenant may put on the shared app tier (burst = 2x).
        // Excess is shed with a 429 — one tenant's stampede must cost that
        // tenant, not everyone's p99. A rate, not a concurrency cap: the
        // measured storm was fast-failing requests, and a concurrency cap
        // bounds residency, not rate (tried, measured, insufficient).
        int tenantMaxRps = intProp(properties, "tenant.max-rps", 250, 1, 100_000, errors);

        int httpPort = intProp(properties, "http.port", 8080, 1, 65_535, errors);

        String logLevel = properties.getProperty("log.level", "INFO").trim().toUpperCase();
        if (!LOG_LEVELS.contains(logLevel)) {
            errors.add("log.level must be one of " + LOG_LEVELS + ", got '" + logLevel + "'");
        }

        String paymentBaseUrl = properties.getProperty("payment.base-url", "http://localhost:9090").trim();
        if (!paymentBaseUrl.startsWith("http://") && !paymentBaseUrl.startsWith("https://")) {
            errors.add("payment.base-url must be an http(s) URL, got '" + paymentBaseUrl + "'");
        }
        long paymentTimeoutMs = longProp(properties, "payment.timeout-ms", 2_000, 100, 30_000, errors);

        // isolation level for the booking CLAIM transaction (the contended one)
        String bookingIsolationLevel = properties
                .getProperty("db.booking-isolation-level", "READ_COMMITTED").trim().toUpperCase();
        if (!ISOLATION_LEVELS.contains(bookingIsolationLevel)) {
            errors.add("db.booking-isolation-level must be one of " + ISOLATION_LEVELS
                    + ", got '" + bookingIsolationLevel + "'");
        }

        // deferred work: hold lifetimes, the sweeper's cadence, and outbox delivery
        int holdsTtlSeconds = intProp(properties, "holds.ttl-seconds", 300, 10, 3_600, errors);
        long sweeperIntervalMs = longProp(properties, "sweeper.interval-ms", 5_000, 100, 3_600_000, errors);
        int sweeperBatchSize = intProp(properties, "sweeper.batch-size", 100, 1, 10_000, errors);
        long sweeperReconcileAfterMs =
                longProp(properties, "sweeper.reconcile-after-ms", 10_000, 500, 3_600_000, errors);
        long outboxPollIntervalMs = longProp(properties, "outbox.poll-interval-ms", 500, 50, 60_000, errors);
        long outboxRetryBaseMs = longProp(properties, "outbox.retry-base-ms", 2_000, 10, 300_000, errors);
        int outboxMaxAttempts = intProp(properties, "outbox.max-attempts", 8, 1, 20, errors);

        if (!errors.isEmpty()) {
            throw new InvalidConfigException(errors);
        }
        return new AppConfig(dbUrl, dbUser, dbPassword, dbPoolSize,
                connectionTimeoutMs, validationTimeoutMs,
                replicaUrl, replicaPoolSize, readsRoute,
                cacheUrl, cacheTtlSeconds, Map.copyOf(tenantRoutes), tenantMaxRps, httpPort, logLevel,
                paymentBaseUrl, paymentTimeoutMs, bookingIsolationLevel,
                holdsTtlSeconds, sweeperIntervalMs, sweeperBatchSize, sweeperReconcileAfterMs,
                outboxPollIntervalMs, outboxRetryBaseMs, outboxMaxAttempts);
    }

    private static String required(Properties properties, String key, List<String> errors) {
        String value = properties.getProperty(key);
        if (value == null || value.isBlank()) {
            errors.add("required property " + key + " is missing");
            return null;
        }
        return value.trim();
    }

    private static int intProp(Properties properties, String key, int defaultValue,
                               int min, int max, List<String> errors) {
        return (int) longProp(properties, key, defaultValue, min, max, errors);
    }

    private static long longProp(Properties properties, String key, long defaultValue,
                                 long min, long max, List<String> errors) {
        String raw = properties.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            long value = Long.parseLong(raw.trim());
            if (value < min || value > max) {
                errors.add(key + " must be between " + min + " and " + max + ", got " + value);
                return defaultValue;
            }
            return value;
        } catch (NumberFormatException e) {
            errors.add(key + " must be an integer, got '" + raw + "'");
            return defaultValue;
        }
    }

    /** For log lines: everything except the password. */
    public String describe() {
        return "dbUrl=" + dbUrl + ", dbUser=" + dbUser + ", dbPoolSize=" + dbPoolSize
                + ", dbConnectionTimeoutMs=" + dbConnectionTimeoutMs
                + ", dbValidationTimeoutMs=" + dbValidationTimeoutMs
                + ", replicaUrl=" + replicaUrl + ", replicaPoolSize=" + replicaPoolSize
                + ", readsRoute=" + readsRoute
                + ", cacheUrl=" + cacheUrl + ", cacheTtlSeconds=" + cacheTtlSeconds
                + ", tenantRoutes=" + tenantRoutes + ", tenantMaxRps=" + tenantMaxRps
                + ", httpPort=" + httpPort + ", logLevel=" + logLevel
                + ", paymentBaseUrl=" + paymentBaseUrl + ", paymentTimeoutMs=" + paymentTimeoutMs
                + ", bookingIsolationLevel=" + bookingIsolationLevel
                + ", holdsTtlSeconds=" + holdsTtlSeconds
                + ", sweeperIntervalMs=" + sweeperIntervalMs
                + ", outboxPollIntervalMs=" + outboxPollIntervalMs;
    }
}
