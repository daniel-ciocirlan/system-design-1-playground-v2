package com.rockthecode.ticketing.repository;

import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.Optional;

/** SQL only; executes against the handle it is given. */
public final class SessionRepository {

    public void insert(Handle handle, String tokenHash, long customerId, Instant expiresAt) {
        handle.createUpdate("""
                        insert into sessions (token_hash, customer_id, expires_at)
                        values (:hash, :customerId, :expiresAt)
                        """)
                .bind("hash", tokenHash)
                .bind("customerId", customerId)
                .bind("expiresAt", expiresAt)
                .execute();
    }

    /** Expiry is enforced at lookup — an expired row answers nothing, even before cleanup. */
    public Optional<Long> findCustomerId(Handle handle, String tokenHash) {
        return handle.createQuery("""
                        select customer_id from sessions
                        where token_hash = :hash and expires_at > now()
                        """)
                .bind("hash", tokenHash)
                .mapTo(Long.class)
                .findOne();
    }

    public int deleteExpired(Handle handle) {
        return handle.createUpdate("delete from sessions where expires_at < now()")
                .execute();
    }
}
