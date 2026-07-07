package com.rockthecode.ticketing.config;

import java.util.List;

/** Thrown at boot when the configuration is missing, incomplete, or inconsistent. Fatal by design. */
public class InvalidConfigException extends RuntimeException {

    private final List<String> errors;

    public InvalidConfigException(List<String> errors) {
        super("invalid configuration: " + String.join("; ", errors));
        this.errors = List.copyOf(errors);
    }

    public List<String> errors() {
        return errors;
    }
}
