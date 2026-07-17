package com.rockthecode.ticketing.repository;

import com.rockthecode.ticketing.domain.Customer;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.mapper.RowMapper;

import java.time.OffsetDateTime;
import java.util.Optional;

/** SQL only; executes against the handle it is given. */
public final class CustomerRepository {

    private static final RowMapper<Customer> CUSTOMER_MAPPER = (rs, ctx) -> new Customer(
            rs.getLong("id"),
            rs.getString("email"),
            rs.getString("first_name"),
            rs.getString("last_name"),
            rs.getString("password_hash"),
            rs.getObject("created_at", OffsetDateTime.class).toInstant());

    private static final String COLUMNS = "id, email, first_name, last_name, password_hash, created_at";

    public Optional<Customer> findByEmail(Handle handle, String email) {
        return handle.createQuery("select " + COLUMNS + " from customers where email = :email")
                .bind("email", email)
                .map(CUSTOMER_MAPPER)
                .findOne();
    }

    public Optional<Customer> findById(Handle handle, long id) {
        return handle.createQuery("select " + COLUMNS + " from customers where id = :id")
                .bind("id", id)
                .map(CUSTOMER_MAPPER)
                .findOne();
    }

    public long insert(Handle handle, String email, String firstName, String lastName,
                       String passwordHash) {
        return handle.createQuery("""
                        insert into customers (email, first_name, last_name, password_hash)
                        values (:email, :firstName, :lastName, :passwordHash)
                        returning id
                        """)
                .bind("email", email)
                .bind("firstName", firstName)
                .bind("lastName", lastName)
                .bind("passwordHash", passwordHash)
                .mapTo(Long.class)
                .one();
    }
}
