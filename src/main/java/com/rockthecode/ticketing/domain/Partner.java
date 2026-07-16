package com.rockthecode.ticketing.domain;

/** A machine consumer of the API. Acts through its service-account customer. */
public record Partner(long id, String name, String status, long customerId) {

    public boolean active() {
        return "ACTIVE".equals(status);
    }
}
