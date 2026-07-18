package com.rockthecode.ticketing.service;

import com.rockthecode.ticketing.auth.Tokens;
import com.rockthecode.ticketing.metrics.Metrics;
import com.rockthecode.ticketing.repository.OutboxRepository;
import com.rockthecode.ticketing.tenancy.TenantDatasources;
import org.jdbi.v3.core.Jdbi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

/**
 * Drains the outbox. Claim (short txn, leased) -> POST (no txn held — the partner's
 * latency is the partner's problem) -> record outcome (short txn). Failures back
 * off exponentially; past the attempt budget a row goes DEAD, visible in SQL,
 * instead of retrying forever.
 */
public final class WebhookDeliveryService {

    private static final Logger log = LoggerFactory.getLogger(WebhookDeliveryService.class);
    private static final Duration POST_TIMEOUT = Duration.ofSeconds(5);
    private static final long MAX_BACKOFF_MS = 5 * 60_000;

    private final TenantDatasources tenants;
    private final OutboxRepository outbox;
    private final Metrics metrics;
    private final HttpClient http;
    private final int batchSize;
    private final long retryBaseMs;
    private final int maxAttempts;

    public WebhookDeliveryService(TenantDatasources tenants, OutboxRepository outbox, Metrics metrics,
                                  int batchSize, long retryBaseMs, int maxAttempts) {
        this.tenants = tenants;
        this.outbox = outbox;
        this.metrics = metrics;
        this.http = HttpClient.newBuilder().connectTimeout(POST_TIMEOUT).build();
        this.batchSize = batchSize;
        this.retryBaseMs = retryBaseMs;
        this.maxAttempts = maxAttempts;
        metrics.describe("webhook_deliveries_total", "Webhook delivery attempts by outcome");
    }

    /** One drain pass: deliver every due row once. Returns deliveries that succeeded. */
    public int deliverDueBatch() {
        int delivered = 0;
        // every data plane writes its own outbox in its own settle transactions,
        // so every plane gets drained — extraction multiplies the second clock
        for (Jdbi db : tenants.all()) {
            List<OutboxRepository.Delivery> due = db.inTransaction(handle ->
                    outbox.claimDue(handle, batchSize, POST_TIMEOUT.toSeconds() + 5));
            for (OutboxRepository.Delivery delivery : due) {
                // the worker joins the originating request's trace for the duration of
                // this delivery: its log lines grep together with the request's
                if (delivery.correlationId() != null) {
                    MDC.put("correlationId", delivery.correlationId());
                }
                try {
                    if (deliverOne(db, delivery)) {
                        delivered++;
                    }
                } finally {
                    MDC.remove("correlationId");
                }
            }
        }
        return delivered;
    }

    private boolean deliverOne(Jdbi db, OutboxRepository.Delivery delivery) {
        boolean ok = post(delivery);
        if (ok) {
            db.useHandle(handle -> outbox.markDelivered(handle, delivery.id()));
            metrics.increment("webhook_deliveries_total", "outcome", "delivered");
            log.info("webhook delivery {} delivered (attempt {}, url={})",
                    delivery.id(), delivery.attempts(), delivery.url());
            return true;
        }
        boolean dead = delivery.attempts() >= maxAttempts;
        long backoffMs = Math.min(MAX_BACKOFF_MS, retryBaseMs << Math.min(20, delivery.attempts() - 1));
        db.useHandle(handle -> outbox.recordFailure(handle, delivery.id(), backoffMs, dead));
        metrics.increment("webhook_deliveries_total", "outcome", dead ? "dead" : "retried");
        if (dead) {
            log.error("webhook delivery {} DEAD after {} attempts (url={})",
                    delivery.id(), delivery.attempts(), delivery.url());
        } else {
            log.warn("webhook delivery {} failed (attempt {}); retrying in {}ms",
                    delivery.id(), delivery.attempts(), backoffMs);
        }
        return false;
    }

    private boolean post(OutboxRepository.Delivery delivery) {
        try {
            // the signature proves both sender identity and payload integrity — the
            // receiver recomputes the HMAC with the shared secret and compares
            String signature = Tokens.hmacSha256Hex(delivery.secret(), delivery.payload());
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(delivery.url()))
                    .header("Content-Type", "application/json")
                    .header("X-Webhook-Event", delivery.eventType())
                    .header("X-Webhook-Delivery", String.valueOf(delivery.id()))
                    .header("X-Webhook-Signature", "sha256=" + signature)
                    .timeout(POST_TIMEOUT)
                    .POST(HttpRequest.BodyPublishers.ofString(delivery.payload()));
            if (delivery.correlationId() != null) {
                // the partner's logs can now join the same trace — the id crosses
                // service boundaries exactly the way the inbound header brought it in
                request.header("X-Correlation-Id", delivery.correlationId());
            }
            HttpResponse<Void> response = http.send(request.build(), HttpResponse.BodyHandlers.discarding());
            return response.statusCode() >= 200 && response.statusCode() < 300;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;
        }
    }
}
