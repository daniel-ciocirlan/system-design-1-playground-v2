package com.rockthecode.ticketing;

import com.rockthecode.ticketing.config.AppConfig;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * One real Postgres container shared across the whole test JVM (started lazily,
 * reaped by Testcontainers' Ryuk on JVM exit). Never H2 — the SQL under test is
 * the SQL that runs in production.
 */
public final class TestDatabase {

    private static PostgreSQLContainer<?> container;

    private TestDatabase() {}

    public static synchronized PostgreSQLContainer<?> get() {
        if (container == null) {
            container = new PostgreSQLContainer<>("postgres:16");
            container.start();
        }
        return container;
    }

    /** AppConfig pointing at the container. httpPort is unused: tests start Javalin on port 0. */
    public static AppConfig config(String paymentBaseUrl) {
        PostgreSQLContainer<?> pg = get();
        return new AppConfig(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword(),
                4, 5_000, 1_000,
                null, 10, "primary", // no replica: routed reads all hit the one container
                null, 30,            // no cache: every read misses through
                java.util.Map.of(),  // no extracted tenants
                250,
                0, "INFO", paymentBaseUrl, 1_000, "READ_COMMITTED",
                300, 60_000, 100, 1_000, 60_000, 50, 3);
    }

    /** For tests that never touch the payment path: gateway pointed at a dead port. */
    public static AppConfig config() {
        return config("http://localhost:9");
    }
}
