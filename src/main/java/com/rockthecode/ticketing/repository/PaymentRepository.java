package com.rockthecode.ticketing.repository;

import org.jdbi.v3.core.Handle;

/** SQL only; executes against the handle it is given. One row per charge ATTEMPT. */
public final class PaymentRepository {

    public long insert(Handle handle, long bookingId, long amountMinorUnits,
                       String status, String gatewayPaymentId) {
        return handle.createQuery("""
                        insert into payments (booking_id, amount_minor_units, status, gateway_payment_id)
                        values (:bookingId, :amount, :status, :gatewayPaymentId)
                        returning id
                        """)
                .bind("bookingId", bookingId)
                .bind("amount", amountMinorUnits)
                .bind("status", status)
                .bind("gatewayPaymentId", gatewayPaymentId)
                .mapTo(Long.class)
                .one();
    }
}
