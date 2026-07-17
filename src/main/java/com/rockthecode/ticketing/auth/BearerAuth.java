package com.rockthecode.ticketing.auth;

import com.rockthecode.ticketing.domain.Partner;
import com.rockthecode.ticketing.repository.PartnerRepository;
import io.javalin.http.Context;
import org.jdbi.v3.core.Jdbi;

import java.util.Optional;

/**
 * One Authorization header, two consumer types, two auth models — made explicit:
 *
 *   customer session  opaque token from POST /v1/auth/login, hashed at rest in
 *                     the sessions table (V11) — visible to every replica,
 *                     survives every deploy
 *   partner token     static credential, SHA-256 hash at rest in the partners
 *                     table; revoked by flipping status, no deploy needed
 *
 * Resolution order: sessions first (customers are the common case), then the
 * partners table — one indexed lookup each. Both resolve to a customer id,
 * because a partner acts through its service-account customer — one ownership
 * model downstream.
 */
public final class BearerAuth {

    private final SessionStore sessions;
    private final Jdbi jdbi;
    private final PartnerRepository partners;

    public BearerAuth(SessionStore sessions, Jdbi jdbi, PartnerRepository partners) {
        this.sessions = sessions;
        this.jdbi = jdbi;
        this.partners = partners;
    }

    /** For protected handlers: resolves the Authorization header or throws (401/403). */
    public long requireCustomer(Context ctx) {
        String header = ctx.header("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            throw new UnauthorizedException("missing bearer token");
        }
        String token = header.substring("Bearer ".length()).trim();

        Optional<Long> session = sessions.customerIdFor(token);
        if (session.isPresent()) {
            return session.get();
        }

        Optional<Partner> partner = jdbi.withHandle(handle ->
                partners.findByTokenHash(handle, Tokens.sha256Hex(token)));
        if (partner.isEmpty()) {
            throw new UnauthorizedException("invalid or expired token");
        }
        if (!partner.get().active()) {
            // 403, not 401: the token is real, the access is revoked — tell them so
            throw new ForbiddenException(
                    "partner '" + partner.get().name() + "' is disabled; contact support");
        }
        return partner.get().customerId();
    }
}
