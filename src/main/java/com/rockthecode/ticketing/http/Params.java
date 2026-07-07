package com.rockthecode.ticketing.http;

import com.rockthecode.ticketing.service.ValidationException;
import io.javalin.http.Context;

/** Small, explicit request-parameter parsing. Bad input becomes a structured 400, never a 500. */
final class Params {

    private Params() {}

    static long pathLong(Context ctx, String name) {
        String raw = ctx.pathParam(name);
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw new ValidationException(name, "must be a number, got '" + raw + "'");
        }
    }

    static int queryInt(Context ctx, String name, int defaultValue, int min, int max) {
        String raw = ctx.queryParam(name);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        int value;
        try {
            value = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new ValidationException(name, "must be an integer, got '" + raw + "'");
        }
        if (value < min || value > max) {
            throw new ValidationException(name, "must be between " + min + " and " + max + ", got " + value);
        }
        return value;
    }
}
