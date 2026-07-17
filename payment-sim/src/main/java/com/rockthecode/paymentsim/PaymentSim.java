package com.rockthecode.paymentsim;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * A fake payment gateway ("mini-Stripe") for the course. One endpoint, two knobs:
 *
 *   POST /charge {"amountMinorUnits": 12500, "reference": "booking-42"}
 *     -> 200 {"paymentId": "pay_...", "status": "SUCCEEDED" | "DECLINED", "simulatedLatencyMs": 100}
 *
 * Knobs (env for the container, constructor for tests):
 *   PAYMENT_LATENCY_MS   fixed latency per charge (default 100)
 *   PAYMENT_DECLINE_RATE fraction of charges declined at random (default 0.0)
 *
 * why: latency is a PARKED WAIT on a virtual thread, not work — so it stays flat
 * under any load our app can generate. That is deliberate lab control: a real
 * gateway would degrade under load; ours must not, so that every millisecond of
 * degradation we measure belongs to our system.
 */
public final class PaymentSim {

    private static final Logger log = LoggerFactory.getLogger(PaymentSim.class);
    private static final ObjectMapper json = new ObjectMapper();

    private final Javalin app;
    private volatile long latencyMs;
    private volatile double declineRate;
    // the gateway's ledger: last charge outcome per reference. Real gateways keep
    // this forever; ours keeps it as long as the process lives — enough for the
    // reconciliation story ("only the gateway knows what happened").
    private final java.util.concurrent.ConcurrentHashMap<String, Map<String, Object>> charges =
            new java.util.concurrent.ConcurrentHashMap<>();

    public PaymentSim(long latencyMs, double declineRate) {
        this.latencyMs = latencyMs;
        this.declineRate = declineRate;
        this.app = Javalin.create(cfg -> {
            cfg.showJavalinBanner = false;
            cfg.useVirtualThreads = true; // why: 10k concurrent sleeps cost ~nothing
        });

        app.get("/health", ctx -> ctx.json(Map.of("status", "up")));

        // Lab control panel: flip the knobs at runtime without restarting the
        // container — the way a real gateway's test-mode dashboard would.
        app.post("/admin/knobs", ctx -> {
            JsonNode body = json.readTree(ctx.body());
            if (body.hasNonNull("latencyMs")) {
                this.latencyMs = body.get("latencyMs").asLong();
            }
            if (body.hasNonNull("declineRate")) {
                this.declineRate = body.get("declineRate").asDouble();
            }
            log.info("knobs set: latencyMs={}, declineRate={}", this.latencyMs, this.declineRate);
            ctx.json(Map.of("latencyMs", this.latencyMs, "declineRate", this.declineRate));
        });

        app.post("/charge", ctx -> {
            JsonNode body = json.readTree(ctx.body());
            long amount = body.path("amountMinorUnits").asLong(-1);
            String reference = body.path("reference").asText("");
            if (amount < 0 || reference.isBlank()) {
                ctx.status(400).json(Map.of("error", "amountMinorUnits and reference are required"));
                return;
            }

            // why: this.latencyMs/this.declineRate — the fields, NOT the constructor
            // params (which would shadow them and freeze the knobs at construction).
            Thread.sleep(this.latencyMs);

            boolean declined = ThreadLocalRandom.current().nextDouble() < this.declineRate;
            String paymentId = "pay_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
            log.info("charge {} amount={} reference={} -> {}", paymentId, amount, reference,
                    declined ? "DECLINED" : "SUCCEEDED");
            Map<String, Object> record = Map.of(
                    "paymentId", paymentId,
                    "status", declined ? "DECLINED" : "SUCCEEDED",
                    "amountMinorUnits", amount,
                    "reference", reference);
            charges.put(reference, record);
            ctx.json(Map.of(
                    "paymentId", paymentId,
                    "status", declined ? "DECLINED" : "SUCCEEDED",
                    "simulatedLatencyMs", this.latencyMs));
        });

        // Charge lookup by reference — what a caller uses to RECONCILE an unknown
        // outcome ("did my charge for booking-42 actually happen?").
        app.get("/charges/{reference}", ctx -> {
            Map<String, Object> record = charges.get(ctx.pathParam("reference"));
            if (record == null) {
                ctx.status(404).json(Map.of("error", "no charge recorded for this reference"));
            } else {
                ctx.json(record);
            }
        });
    }

    public PaymentSim start(int port) {
        app.start(port);
        return this;
    }

    public int port() {
        return app.port();
    }

    public void stop() {
        app.stop();
    }

    /** Test hook: forget the charge ledger (test DBs restart ids, so references repeat). */
    public void clearCharges() {
        charges.clear();
    }

    /** Test hooks: flip behavior at runtime without restarting. */
    public void setDeclineRate(double declineRate) {
        this.declineRate = declineRate;
    }

    public void setLatencyMs(long latencyMs) {
        this.latencyMs = latencyMs;
    }

    public static void main(String[] args) {
        long latency = Long.parseLong(env("PAYMENT_LATENCY_MS", "100"));
        double declineRate = Double.parseDouble(env("PAYMENT_DECLINE_RATE", "0.0"));
        int port = Integer.parseInt(env("PORT", "9090"));
        new PaymentSim(latency, declineRate).start(port);
        log.info("payment-sim listening on {} (latencyMs={}, declineRate={})", port, latency, declineRate);
    }

    private static String env(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }
}
