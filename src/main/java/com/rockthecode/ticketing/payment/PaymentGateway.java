package com.rockthecode.ticketing.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * HTTP client for the external payment gateway. Plain JDK HttpClient — the call,
 * its timeout, and its failure modes are all visible.
 */
public final class PaymentGateway {

    /** One charge attempt's outcome. Declines are outcomes, not exceptions. */
    public record ChargeResult(String paymentId, boolean succeeded) {}

    private final HttpClient http;
    private final URI chargeUri;
    private final String baseUrl;
    private final Duration timeout;
    private final ObjectMapper json;

    public PaymentGateway(String baseUrl, long timeoutMs, ObjectMapper json) {
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(timeoutMs))
                .build();
        this.baseUrl = baseUrl.replaceAll("/$", "");
        this.chargeUri = URI.create(this.baseUrl + "/charge");
        this.timeout = Duration.ofMillis(timeoutMs);
        this.json = json;
    }

    /**
     * Reconciliation read: the gateway's own record for a reference. Empty = the
     * gateway never processed a charge for it (safe to treat as not-charged).
     * @throws PaymentGatewayException when the gateway cannot be asked right now.
     */
    public java.util.Optional<ChargeResult> lookupCharge(String reference) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/charges/" + reference))
                    .timeout(timeout)
                    .GET()
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404) {
                return java.util.Optional.empty();
            }
            if (response.statusCode() != 200) {
                throw new PaymentGatewayException("gateway lookup returned HTTP " + response.statusCode());
            }
            JsonNode payload = json.readTree(response.body());
            return java.util.Optional.of(new ChargeResult(
                    payload.path("paymentId").asText(),
                    "SUCCEEDED".equals(payload.path("status").asText())));
        } catch (PaymentGatewayException e) {
            throw e;
        } catch (Exception e) {
            throw new PaymentGatewayException("gateway lookup failed: " + e.getMessage(), e);
        }
    }

    /** @throws PaymentGatewayException when the gateway is unreachable, times out, or misbehaves. */
    public ChargeResult charge(long amountMinorUnits, String reference) {
        String body;
        try {
            body = json.writeValueAsString(new ChargeRequest(amountMinorUnits, reference));
            HttpRequest request = HttpRequest.newBuilder(chargeUri)
                    .header("Content-Type", "application/json")
                    .timeout(timeout)
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new PaymentGatewayException("gateway returned HTTP " + response.statusCode());
            }
            JsonNode payload = json.readTree(response.body());
            return new ChargeResult(
                    payload.path("paymentId").asText(),
                    "SUCCEEDED".equals(payload.path("status").asText()));
        } catch (PaymentGatewayException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PaymentGatewayException("interrupted while charging", e);
        } catch (Exception e) {
            throw new PaymentGatewayException("gateway unreachable: " + e.getMessage(), e);
        }
    }

    private record ChargeRequest(long amountMinorUnits, String reference) {}
}
