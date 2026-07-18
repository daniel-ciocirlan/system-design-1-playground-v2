package com.rockthecode.ticketing.http;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.rockthecode.ticketing.auth.ForbiddenException;
import com.rockthecode.ticketing.auth.UnauthorizedException;
import com.rockthecode.ticketing.ops.ShutdownInProgressException;
import com.rockthecode.ticketing.service.ConflictException;
import com.rockthecode.ticketing.service.IdempotencyInFlightException;
import com.rockthecode.ticketing.service.IdempotencyKeyReuseException;
import com.rockthecode.ticketing.service.NotFoundException;
import com.rockthecode.ticketing.service.PaymentDeclinedException;
import com.rockthecode.ticketing.service.PaymentUnavailableException;
import com.rockthecode.ticketing.service.ValidationException;
import com.rockthecode.ticketing.tenancy.TenantOverCapacityException;
import io.javalin.Javalin;
import io.javalin.http.Context;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * The single place where exceptions become HTTP responses. Every error body has the
 * same shape: { code, message, traceId } (+ field detail for validation failures).
 * Stack traces never leave the process — they go to the log, keyed by the traceId
 * the client received, which is how an operator connects a support ticket to a log line.
 */
public final class ErrorMapper {

    private static final Logger log = LoggerFactory.getLogger(ErrorMapper.class);
    private static final String HANDLED = "error.handled";

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ErrorResponse(
            String code,
            String message,
            String traceId,
            List<ValidationException.FieldError> fields
    ) {}

    private ErrorMapper() {}

    public static void install(Javalin app) {
        app.exception(ValidationException.class, (e, ctx) ->
                respond(ctx, 400, "VALIDATION_FAILED", e.getMessage(), e.fieldErrors()));
        app.exception(NotFoundException.class, (e, ctx) ->
                respond(ctx, 404, "NOT_FOUND", e.getMessage(), null));
        app.exception(ConflictException.class, (e, ctx) ->
                respond(ctx, 409, e.code(), e.getMessage(), null));
        app.exception(UnauthorizedException.class, (e, ctx) ->
                respond(ctx, 401, "UNAUTHORIZED", e.getMessage(), null));
        app.exception(ForbiddenException.class, (e, ctx) ->
                respond(ctx, 403, "FORBIDDEN", e.getMessage(), null));
        app.exception(IdempotencyKeyReuseException.class, (e, ctx) ->
                respond(ctx, 422, "IDEMPOTENCY_KEY_REUSE", e.getMessage(), null));
        app.exception(IdempotencyInFlightException.class, (e, ctx) ->
                respond(ctx, 409, "IDEMPOTENCY_KEY_IN_FLIGHT", e.getMessage(), null));
        app.exception(PaymentDeclinedException.class, (e, ctx) ->
                respond(ctx, 402, "PAYMENT_DECLINED", e.getMessage(), null));
        app.exception(PaymentUnavailableException.class, (e, ctx) ->
                respond(ctx, 502, "PAYMENT_UNAVAILABLE",
                        "payment gateway unreachable; your booking was not confirmed", null));
        app.exception(TenantOverCapacityException.class, (e, ctx) ->
                respond(ctx, 429, "TENANT_OVER_CAPACITY", e.getMessage(), null));
        app.exception(ShutdownInProgressException.class, (e, ctx) ->
                respond(ctx, 503, "SHUTTING_DOWN", "server is draining; retry", null));
        app.exception(Exception.class, (e, ctx) -> {
            log.error("unhandled exception on {} {}", ctx.method(), ctx.path(), e);
            respond(ctx, 500, "INTERNAL_ERROR", "unexpected server error", null);
        });

        // Unmatched routes: Javalin's default 404 has a plain-text body; make it match
        // our error shape. The attribute guard keeps this from clobbering bodies our
        // own exception handlers already wrote.
        app.error(404, ctx -> {
            if (ctx.attribute(HANDLED) != null) {
                return;
            }
            // A pre-versioning API path deserves a pointer, not a shrug. Deliberately a
            // 404, not a 301: redirects hide the contract change, and clients following
            // one across a POST can drop the body (or downgrade the method) silently.
            if (isUnversionedApiPath(ctx.path())) {
                respond(ctx, 404, "UNVERSIONED_PATH",
                        "this API is versioned; try /v1" + ctx.path() + " (see docs/api.md)", null);
                return;
            }
            respond(ctx, 404, "NOT_FOUND", "no route for " + ctx.method() + " " + ctx.path(), null);
        });
    }

    private static boolean isUnversionedApiPath(String path) {
        return path.startsWith("/auth/") || path.startsWith("/events")
                || path.startsWith("/me/") || path.startsWith("/organizers/");
    }

    private static void respond(Context ctx, int status, String code, String message,
                                List<ValidationException.FieldError> fields) {
        ctx.attribute(HANDLED, Boolean.TRUE);
        ctx.status(status).json(new ErrorResponse(code, message, ctx.attribute(CorrelationId.CTX_ATTRIBUTE), fields));
    }
}
