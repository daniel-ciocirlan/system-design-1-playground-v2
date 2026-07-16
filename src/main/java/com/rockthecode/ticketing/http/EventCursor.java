package com.rockthecode.ticketing.http;

import com.rockthecode.ticketing.service.ValidationException;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

/**
 * The pagination cursor for GET /v1/events: the (starts_at, id) keyset position of
 * the last row the client saw, wrapped in base64url so it travels as one opaque
 * token. Opaque is the contract: clients store and echo it, never parse it — which
 * keeps the encoding (and the sort key behind it) free to change without a version
 * bump. That is also why this class lives in the http package: the cursor is wire
 * format, not domain; the service layer only ever sees the decoded keyset values.
 */
record EventCursor(Instant startsAt, long id) {

    static String encode(Instant startsAt, long id) {
        String raw = startsAt.toString() + "|" + id;
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    /** Any malformed token — truncated, hand-edited, from an old format — is a 400, never a 500. */
    static EventCursor decode(String token) {
        try {
            String raw = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
            int separator = raw.lastIndexOf('|');
            if (separator < 0) {
                throw new IllegalArgumentException("missing separator");
            }
            return new EventCursor(
                    Instant.parse(raw.substring(0, separator)),
                    Long.parseLong(raw.substring(separator + 1)));
        } catch (RuntimeException e) {
            throw new ValidationException("cursor",
                    "not a valid cursor — pass a nextCursor value from a previous page, unmodified");
        }
    }
}
