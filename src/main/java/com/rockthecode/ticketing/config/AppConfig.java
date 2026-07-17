package com.rockthecode.ticketing.config;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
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
        int httpPort,
        String logLevel,
        String paymentBaseUrl,
        long paymentTimeoutMs,
        String bookingIsolationLevel,
        String idempotencyStore,
        int holdsTtlSeconds,
        long sweeperIntervalMs,
        int sweeperBatchSize,
        long sweeperReconcileAfterMs,
        long outboxPollIntervalMs,
        long outboxRetryBaseMs,
        int outboxMaxAttempts
) {

    private static final Set<String> LOG_LEVELS = Set.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR");
    private static final Set<String> ISOLATION_LEVELS =
            Set.of("READ_COMMITTED", "REPEATABLE_READ", "SERIALIZABLE");
    private static final Set<String> IDEMPOTENCY_STORES = Set.of("db", "memory");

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

        // where "has this booking intent already run?" lives: db (durable, default)
        // or memory (in-process)
        String idempotencyStore = properties.getProperty("idempotency.store", "db").trim().toLowerCase();
        if (!IDEMPOTENCY_STORES.contains(idempotencyStore)) {
            errors.add("idempotency.store must be one of " + IDEMPOTENCY_STORES
                    + ", got '" + idempotencyStore + "'");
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
                connectionTimeoutMs, validationTimeoutMs, httpPort, logLevel,
                paymentBaseUrl, paymentTimeoutMs, bookingIsolationLevel, idempotencyStore,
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
                + ", httpPort=" + httpPort + ", logLevel=" + logLevel
                + ", paymentBaseUrl=" + paymentBaseUrl + ", paymentTimeoutMs=" + paymentTimeoutMs
                + ", bookingIsolationLevel=" + bookingIsolationLevel
                + ", idempotencyStore=" + idempotencyStore
                + ", holdsTtlSeconds=" + holdsTtlSeconds
                + ", sweeperIntervalMs=" + sweeperIntervalMs
                + ", outboxPollIntervalMs=" + outboxPollIntervalMs;
    }
}
