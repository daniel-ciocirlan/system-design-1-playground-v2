package com.rockthecode.ticketing.service;

import java.util.List;

/** Bad input, with field-level detail. Mapped to HTTP 400 by the ErrorMapper. */
public class ValidationException extends RuntimeException {

    public record FieldError(String field, String message) {}

    private final List<FieldError> fieldErrors;

    public ValidationException(List<FieldError> fieldErrors) {
        super("request validation failed");
        this.fieldErrors = List.copyOf(fieldErrors);
    }

    public ValidationException(String field, String message) {
        this(List.of(new FieldError(field, message)));
    }

    public List<FieldError> fieldErrors() {
        return fieldErrors;
    }
}
