package com.rockthecode.ticketing.tenancy;

/** One tenant is over its concurrent-request budget; the request was shed, not queued. */
public final class TenantOverCapacityException extends RuntimeException {
    public TenantOverCapacityException(String tenant) {
        super("tenant " + tenant + " is over its concurrent-request budget; retry shortly");
    }
}
