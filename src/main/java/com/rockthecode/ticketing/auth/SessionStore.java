package com.rockthecode.ticketing.auth;

import io.javalin.http.Context;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Login sessions: opaque bearer token -> customer id. */
public final class SessionStore {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final ConcurrentHashMap<String, Long> sessions = new ConcurrentHashMap<>();

    public String create(long customerId) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        sessions.put(token, customerId);
        return token;
    }

    public Optional<Long> customerIdFor(String token) {
        return Optional.ofNullable(sessions.get(token));
    }

    /** For protected handlers: resolves the Authorization header or throws (-> 401). */
    public long requireCustomer(Context ctx) {
        String header = ctx.header("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            throw new UnauthorizedException("missing bearer token");
        }
        return customerIdFor(header.substring("Bearer ".length()).trim())
                .orElseThrow(() -> new UnauthorizedException("invalid or expired token"));
    }
}
