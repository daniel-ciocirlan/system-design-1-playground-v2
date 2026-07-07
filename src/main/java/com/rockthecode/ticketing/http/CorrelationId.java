package com.rockthecode.ticketing.http;

import io.javalin.Javalin;
import org.slf4j.MDC;

import java.util.UUID;

/**
 * Per-request trace id: read from an inbound X-Correlation-Id header (so callers can
 * stitch traces across services) or generated. Placed in the SLF4J MDC so every log
 * line for the request carries it, and echoed back on the response.
 *
 * why: with one virtual thread per request, thread-local MDC is exactly the right
 * scope — no async context propagation needed.
 */
public final class CorrelationId {

    public static final String HEADER = "X-Correlation-Id";
    public static final String MDC_KEY = "correlationId";
    public static final String CTX_ATTRIBUTE = "correlationId";

    private CorrelationId() {}

    /** Must be installed BEFORE any other handler so the id exists for the whole request. */
    public static void install(Javalin app) {
        app.before(ctx -> {
            String id = sanitize(ctx.header(HEADER));
            if (id == null) {
                id = UUID.randomUUID().toString();
            }
            ctx.attribute(CTX_ATTRIBUTE, id);
            MDC.put(MDC_KEY, id);
            ctx.header(HEADER, id);
        });
        app.after(ctx -> MDC.remove(MDC_KEY));
    }

    private static String sanitize(String raw) {
        if (raw == null) {
            return null;
        }
        // why: the header is attacker-controlled input that ends up in logs — cap the
        // length and strip anything that could mangle a log stream.
        String cleaned = raw.trim().replaceAll("[^\\w.\\-]", "");
        if (cleaned.isEmpty()) {
            return null;
        }
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
    }
}
