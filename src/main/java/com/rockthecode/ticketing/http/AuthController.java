package com.rockthecode.ticketing.http;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rockthecode.ticketing.auth.Passwords;
import com.rockthecode.ticketing.auth.BearerAuth;
import com.rockthecode.ticketing.auth.SessionStore;
import com.rockthecode.ticketing.auth.UnauthorizedException;
import com.rockthecode.ticketing.domain.Customer;
import com.rockthecode.ticketing.repository.CustomerRepository;
import com.rockthecode.ticketing.service.ValidationException;
import io.javalin.http.Context;
import org.jdbi.v3.core.Jdbi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;

/**
 * Login for the storefront. Verifies PBKDF2 credentials, issues an opaque bearer
 * token held in the SessionStore.
 */
public final class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    private record LoginRequest(String email, String password) {}

    /** What the client learns about a customer — never the password hash. */
    public record CustomerView(long id, String email, String fullName) {
        static CustomerView of(Customer customer) {
            return new CustomerView(customer.id(), customer.email(), customer.fullName());
        }
    }

    public record LoginResponse(String token, CustomerView customer) {}

    private final Jdbi jdbi;
    private final CustomerRepository customers;
    private final SessionStore sessions;
    private final BearerAuth auth;
    private final ObjectMapper objectMapper;

    public AuthController(Jdbi jdbi, CustomerRepository customers, SessionStore sessions,
                          BearerAuth auth, ObjectMapper objectMapper) {
        this.jdbi = jdbi;
        this.customers = customers;
        this.sessions = sessions;
        this.auth = auth;
        this.objectMapper = objectMapper;
    }

    public void login(Context ctx) {
        LoginRequest request;
        try {
            request = objectMapper.readValue(ctx.body(), LoginRequest.class);
        } catch (JsonProcessingException e) {
            throw new ValidationException("body", "malformed JSON request body");
        }
        if (request.email() == null || request.email().isBlank()
                || request.password() == null || request.password().isEmpty()) {
            throw new ValidationException("email", "email and password are required");
        }

        Optional<Customer> customer = jdbi.withHandle(handle ->
                customers.findByEmail(handle, request.email().trim().toLowerCase()));
        // why: same error for unknown email and wrong password — don't leak which
        // emails have accounts.
        if (customer.isEmpty() || !Passwords.verify(request.password(), customer.get().passwordHash())) {
            throw new UnauthorizedException("invalid email or password");
        }

        String token = sessions.create(customer.get().id());
        log.info("login: customerId={}", customer.get().id());
        ctx.json(new LoginResponse(token, CustomerView.of(customer.get())));
    }

    public void me(Context ctx) {
        // BearerAuth, not sessions directly: a partner token answers "who am I?"
        // too — it resolves to the partner's service-account customer
        long customerId = auth.requireCustomer(ctx);
        Customer customer = jdbi.withHandle(handle -> customers.findById(handle, customerId))
                .orElseThrow(() -> new UnauthorizedException("unknown customer"));
        ctx.json(CustomerView.of(customer));
    }
}
