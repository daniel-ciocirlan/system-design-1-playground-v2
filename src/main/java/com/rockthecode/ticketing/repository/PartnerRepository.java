package com.rockthecode.ticketing.repository;

import com.rockthecode.ticketing.domain.Partner;
import org.jdbi.v3.core.Handle;

import java.util.Optional;

/** SQL only. Lookup is by token HASH — the plaintext token never reaches the database. */
public final class PartnerRepository {

    public Optional<Partner> findByTokenHash(Handle handle, String tokenHash) {
        return handle.createQuery("""
                        select id, name, status, customer_id
                        from partners where token_hash = :hash
                        """)
                .bind("hash", tokenHash)
                .map((rs, ctx) -> new Partner(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getString("status"),
                        rs.getLong("customer_id")))
                .findOne();
    }

    public long insert(Handle handle, String name, String tokenHash, String status, long customerId) {
        return handle.createQuery("""
                        insert into partners (name, token_hash, status, customer_id)
                        values (:name, :hash, :status, :customerId)
                        returning id
                        """)
                .bind("name", name)
                .bind("hash", tokenHash)
                .bind("status", status)
                .bind("customerId", customerId)
                .mapTo(Long.class)
                .one();
    }
}
