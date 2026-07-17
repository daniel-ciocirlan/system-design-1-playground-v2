package com.rockthecode.ticketing.domain;

import java.time.Instant;

/** passwordHash never leaves the process — controllers serialize explicit view records. */
public record Customer(long id, String email, String firstName, String lastName,
                       String passwordHash, Instant createdAt) {

    /** The API's shape (S3: the contract outlives the schema that once mirrored it). */
    public String fullName() {
        return firstName + " " + lastName;
    }
}
