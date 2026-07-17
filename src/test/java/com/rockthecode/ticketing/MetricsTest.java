package com.rockthecode.ticketing;

import com.rockthecode.ticketing.metrics.Metrics;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The metrics core is plain arithmetic — pin it with plain unit tests (no
 * containers): counter/label identity, cumulative histogram buckets, and the
 * Prometheus text format that Prometheus will actually parse.
 */
class MetricsTest {

    @Test
    void countersAreSeriesPerLabelSet() {
        Metrics metrics = new Metrics();
        metrics.increment("http_requests_total", "route", "/v1/events", "method", "GET", "status", "200");
        metrics.increment("http_requests_total", "route", "/v1/events", "method", "GET", "status", "200");
        metrics.increment("http_requests_total", "route", "/v1/events", "method", "GET", "status", "400");

        String out = metrics.render();
        assertTrue(out.contains("# TYPE http_requests_total counter"), out);
        // labels render sorted by name — a stable series identity regardless of call-site order
        assertTrue(out.contains(
                "http_requests_total{method=\"GET\",route=\"/v1/events\",status=\"200\"} 2"), out);
        assertTrue(out.contains(
                "http_requests_total{method=\"GET\",route=\"/v1/events\",status=\"400\"} 1"), out);
    }

    @Test
    void histogramBucketsAreCumulativeAndEndAtInf() {
        Metrics metrics = new Metrics();
        metrics.observe("d_ms", 1, "route", "/x");     // fits le=1
        metrics.observe("d_ms", 3, "route", "/x");     // fits le=5
        metrics.observe("d_ms", 99_999, "route", "/x"); // beyond every bound -> +Inf only

        String out = metrics.render();
        assertTrue(out.contains("d_ms_bucket{route=\"/x\",le=\"1\"} 1"), out);
        // cumulative: the le=5 bucket contains the le=1 observation too
        assertTrue(out.contains("d_ms_bucket{route=\"/x\",le=\"5\"} 2"), out);
        assertTrue(out.contains("d_ms_bucket{route=\"/x\",le=\"10000\"} 2"), out);
        assertTrue(out.contains("d_ms_bucket{route=\"/x\",le=\"+Inf\"} 3"), out);
        assertTrue(out.contains("d_ms_sum{route=\"/x\"} 100003"), out);
        assertTrue(out.contains("d_ms_count{route=\"/x\"} 3"), out);
    }

    @Test
    void gaugesAnswerAtScrapeTime() {
        Metrics metrics = new Metrics();
        long[] value = {7};
        metrics.gauge("outbox_pending", () -> value[0]);

        assertTrue(metrics.render().contains("outbox_pending 7"));
        value[0] = 42; // no re-registration — the supplier is asked again on the next scrape
        assertTrue(metrics.render().contains("outbox_pending 42"));
    }

    @Test
    void typeHeaderAppearsOncePerMetricNotPerSeries() {
        Metrics metrics = new Metrics();
        metrics.describe("webhook_deliveries_total", "Webhook delivery attempts by outcome");
        metrics.increment("webhook_deliveries_total", "outcome", "delivered");
        metrics.increment("webhook_deliveries_total", "outcome", "dead");

        String out = metrics.render();
        assertEquals(1, out.split("# TYPE webhook_deliveries_total counter", -1).length - 1, out);
        assertEquals(1, out.split("# HELP webhook_deliveries_total ", -1).length - 1, out);
    }

    @Test
    void labelValuesAreEscaped() {
        Metrics metrics = new Metrics();
        metrics.increment("t_total", "route", "say \"hi\"");
        String out = metrics.render();
        assertTrue(out.contains("t_total{route=\"say \\\"hi\\\"\"} 1"), out);
        assertFalse(out.contains("say \"hi\""), "raw unescaped quote must not appear: " + out);
    }
}
