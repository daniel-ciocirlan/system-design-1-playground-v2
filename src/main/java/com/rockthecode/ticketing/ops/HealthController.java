package com.rockthecode.ticketing.ops;

import io.javalin.http.Context;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * The operational endpoints.
 * /health = liveness: "the process is up" — cheap, touches nothing.
 * /ready  = readiness: "send me traffic" — actually borrows a pooled connection and
 * pings the database, and goes red the moment a drain starts.
 */
public final class HealthController {

    private static final Logger log = LoggerFactory.getLogger(HealthController.class);

    public record Status(String status) {}

    private final DataSource dataSource;
    private final RequestTracker tracker;

    public HealthController(DataSource dataSource, RequestTracker tracker) {
        this.dataSource = dataSource;
        this.tracker = tracker;
    }

    public void health(Context ctx) {
        ctx.json(new Status("up"));
    }

    public void ready(Context ctx) {
        if (tracker.isDraining()) {
            ctx.status(503).json(new Status("draining"));
            return;
        }
        // why: checkout goes through the pool on purpose — if the pool is exhausted or the
        // DB is gone, readiness should say so within the pool's connection timeout.
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("select 1");
            ctx.json(new Status("ready"));
        } catch (SQLException e) {
            log.warn("readiness probe failed: {}", e.getMessage());
            ctx.status(503).json(new Status("unavailable"));
        }
    }
}
