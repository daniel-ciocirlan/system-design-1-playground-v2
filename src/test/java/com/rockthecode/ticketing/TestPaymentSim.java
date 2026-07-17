package com.rockthecode.ticketing;

import com.rockthecode.paymentsim.PaymentSim;

/**
 * One real payment-sim shared across the test JVM. Low latency to keep tests fast;
 * tests flip declineRate at runtime and MUST reset it (see resetKnobs).
 */
public final class TestPaymentSim {

    private static PaymentSim sim;

    private TestPaymentSim() {}

    public static synchronized PaymentSim get() {
        if (sim == null) {
            sim = new PaymentSim(10, 0.0).start(0);
        }
        return sim;
    }

    public static String baseUrl() {
        return "http://localhost:" + get().port();
    }

    public static void resetKnobs() {
        get().setDeclineRate(0.0);
        get().setLatencyMs(10);
        get().clearCharges();
    }
}
