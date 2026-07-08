package com.rockthecode.ticketing.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * HTTP client for the external payment gateway (payment-sim in this course).
 * Plain JDK HttpClient — the call, its timeout, and its failure modes are all visible.
 *
 * The booking path calls {@link #charge} SYNCHRONOUSLY on the request thread — that
 * coupling (our p99 contains their latency) is deliberate S0 naivety; station S5
 * restructures it.
 */
public final class PaymentGateway {

    /** One charge attempt's outcome. Declines are outcomes, not exceptions. */
    public record ChargeResult(String paymentId, boolean succeeded) {}

    private final HttpClient http;
    private final URI chargeUri;
    private final Duration timeout;
    private final ObjectMapper json;

    public PaymentGateway(String baseUrl, long timeoutMs, ObjectMapper json) {
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(timeoutMs))
                .build();
        this.chargeUri = URI.create(baseUrl.replaceAll("/$", "") + "/charge");
        this.timeout = Duration.ofMillis(timeoutMs);
        this.json = json;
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
