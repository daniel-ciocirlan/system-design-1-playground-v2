package com.rockthecode.ticketing;

import com.rockthecode.ticketing.bootstrap.CompositionRoot;
import io.javalin.Javalin;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The stateless app tier, pinned (S8): a login is a fact in the DATABASE, not a
 * souvenir of one process — any replica honors it, and it outlives every deploy.
 */
class SessionIT {

    static CompositionRoot root;
    static Javalin server;
    static HttpClient http;
    static String baseUrl;

    @BeforeAll
    static void start() {
        root = CompositionRoot.create(TestDatabase.config());
        server = App.buildServer(root);
        server.start(0);
        baseUrl = "http://localhost:" + server.port();
        http = HttpClient.newHttpClient();
    }

    @AfterAll
    static void stop() {
        server.stop();
        root.close();
    }

    @BeforeEach
    void cleanDatabase() {
        Fixtures.truncateAll(root.jdbi());
    }

    @Test
    void aSessionCreatedOnOneInstanceWorksOnAnother() throws Exception {
        long customerId = Fixtures.customer(root.jdbi(), "roundrobin@test.com");
        String token = root.sessionStore().create(customerId); // "logged in via replica A"

        CompositionRoot rootB = CompositionRoot.create(TestDatabase.config());
        Javalin serverB = App.buildServer(rootB).start(0);
        try {
            HttpResponse<String> viaB = get("http://localhost:" + serverB.port() + "/v1/auth/me", token);
            assertEquals(200, viaB.statusCode(), "replica B honors replica A's login");
        } finally {
            serverB.stop();
            rootB.close();
        }
    }

    @Test
    void aSessionOutlivesTheProcessThatCreatedIt() throws Exception {
        long customerId = Fixtures.customer(root.jdbi(), "restart@test.com");

        // "the old replica": logs the customer in, then dies (a deploy)
        CompositionRoot oldRoot = CompositionRoot.create(TestDatabase.config());
        String token = oldRoot.sessionStore().create(customerId);
        oldRoot.close();

        // the surviving replica still honors the token — nobody got logged out
        assertEquals(200, get(baseUrl + "/v1/auth/me", token).statusCode());
    }

    @Test
    void whatRestsInTheDatabaseIsAHashNotTheToken() throws Exception {
        long customerId = Fixtures.customer(root.jdbi(), "hashed@test.com");
        String token = root.sessionStore().create(customerId);

        String stored = root.jdbi().withHandle(h ->
                h.createQuery("select token_hash from sessions").mapTo(String.class).one());
        assertFalse(stored.contains(token), "a backup of this table must be useless to an attacker");
        assertEquals(64, stored.length(), "sha-256 hex at rest, same rule as partner tokens");
    }

    @Test
    void expiredSessionsAnswerNothingAndAreSweptOnTheSecondClock() throws Exception {
        long customerId = Fixtures.customer(root.jdbi(), "expired@test.com");
        String token = root.sessionStore().create(customerId);
        root.jdbi().useHandle(h ->
                h.createUpdate("update sessions set expires_at = now() - interval '1 minute'").execute());

        // expiry is enforced at lookup, before any cleanup runs...
        assertEquals(401, get(baseUrl + "/v1/auth/me", token).statusCode());
        // ...and the sweeper reclaims the row on its own clock
        root.sweeper().runOnce();
        assertTrue(root.jdbi().withHandle(h ->
                h.createQuery("select count(*) from sessions").mapTo(Long.class).one()) == 0);
    }

    private HttpResponse<String> get(String url, String token) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url))
                        .header("Authorization", "Bearer " + token).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
