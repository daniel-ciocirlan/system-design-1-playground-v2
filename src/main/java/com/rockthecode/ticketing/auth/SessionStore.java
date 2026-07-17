package com.rockthecode.ticketing.auth;

import com.rockthecode.ticketing.repository.SessionRepository;
import org.jdbi.v3.core.Jdbi;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;

/**
 * Login sessions: opaque bearer token -> customer id, stored in the DATABASE.
 *
 * This used to be a ConcurrentHashMap — correct on one instance, and the source
 * of two production bugs the moment there were two: every deploy logged every
 * customer out (the map died with the process), and round-robin routing 401'd
 * half of every customer's requests (each replica had its own map). State that
 * must survive the process or be seen by a sibling lives BEHIND the app tier,
 * not inside it — that is what makes a replica disposable.
 *
 * The token itself is never stored (SHA-256 at rest, same rule as partner
 * tokens): a 256-bit random token is unguessable, so the hash IS the lookup key.
 */
public final class SessionStore {

    private static final SecureRandom RANDOM = new SecureRandom();
    // why a constant, not config: session length is a product decision, not an
    // ops knob — nobody should "tune" logout behavior per environment
    private static final Duration TTL = Duration.ofDays(30);

    private final Jdbi jdbi;
    private final SessionRepository sessions;

    public SessionStore(Jdbi jdbi, SessionRepository sessions) {
        this.jdbi = jdbi;
        this.sessions = sessions;
    }

    public String create(long customerId) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        jdbi.useHandle(handle -> sessions.insert(handle, Tokens.sha256Hex(token),
                customerId, Instant.now().plus(TTL)));
        return token;
    }

    public Optional<Long> customerIdFor(String token) {
        return jdbi.withHandle(handle -> sessions.findCustomerId(handle, Tokens.sha256Hex(token)));
    }

    /** Expired rows answer nothing at lookup; this reclaims their storage on the second clock. */
    public int sweepExpired() {
        return jdbi.withHandle(sessions::deleteExpired);
    }
}
