package com.rockthecode.ticketing.metrics;

import io.javalin.Javalin;
import io.javalin.http.Context;

/**
 * RED at the edge: every request increments a counter (Rate, Errors — the status
 * label carries both) and lands one observation in a duration histogram — from
 * one before/after pair, without touching a single service.
 *
 * The route label is the matched PATTERN ("/v1/events/{id}"), never the raw path:
 * one series per route, not one per event id — label cardinality is a budget,
 * and ids blow it.
 */
public final class HttpMetrics {

    public static final String REQUESTS = "http_requests_total";
    public static final String DURATION = "http_request_duration_ms";

    private static final String START_ATTRIBUTE = "metrics.startNanos";

    private HttpMetrics() {}

    public static void install(Javalin app, Metrics metrics) {
        metrics.describe(REQUESTS, "Requests served, by route pattern, method and status code");
        metrics.describe(DURATION, "Request latency in milliseconds, by route pattern and method");

        app.before(ctx -> ctx.attribute(START_ATTRIBUTE, System.nanoTime()));
        // after handlers run once the response is decided — including error responses,
        // so a 500 shows up in the numbers just like a 200
        app.after(ctx -> {
            Long start = ctx.attribute(START_ATTRIBUTE);
            if (start == null) {
                return;
            }
            long millis = (System.nanoTime() - start) / 1_000_000;
            String route = routePattern(ctx);
            String method = ctx.method().name();
            metrics.increment(REQUESTS, "route", route, "method", method,
                    "status", String.valueOf(ctx.statusCode()));
            metrics.observe(DURATION, millis, "route", route, "method", method);
        });
    }

    private static String routePattern(Context ctx) {
        try {
            String matched = ctx.endpointHandlerPath();
            // Javalin reports unmatched requests with a sentinel sentence, not a path —
            // collapse all of those (scanners, typos, static files) into ONE series
            if (matched == null || matched.isEmpty() || !matched.startsWith("/")) {
                return "unmatched";
            }
            return matched;
        } catch (RuntimeException e) {
            return "unmatched";
        }
    }
}
