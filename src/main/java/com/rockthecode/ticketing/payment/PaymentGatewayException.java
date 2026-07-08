package com.rockthecode.ticketing.payment;

/** The gateway could not be reached or gave an unusable answer (NOT a decline). */
public class PaymentGatewayException extends RuntimeException {

    public PaymentGatewayException(String message) {
        super(message);
    }

    public PaymentGatewayException(String message, Throwable cause) {
        super(message, cause);
    }
}
