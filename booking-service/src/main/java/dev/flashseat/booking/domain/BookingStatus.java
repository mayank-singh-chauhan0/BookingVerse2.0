package dev.flashseat.booking.domain;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * The booking state machine. The table below is the ONLY place that says
 * which status may follow which; {@link Booking} refuses anything else.
 *
 * <pre>
 *  PENDING ──seats.held──► SEATS_HELD ──/pay──► PAYMENT_PENDING ──payment.succeeded──► CONFIRMING ──seats.booked──► CONFIRMED
 *     │                        │                      │                                    │
 *     ├─hold-failed─► FAILED   ├─/cancel─► CANCELLED  ├─payment.failed─► CANCELLED         └─seats.book-failed─► FAILED (+ refund)
 *     ├─/cancel─► CANCELLED    └─timeout─► EXPIRED    └─timeout─► EXPIRED (+ refund if the money comes later)
 *     └─timeout─► EXPIRED
 *
 *  CONFIRMED ──/cancel──► REFUND_PENDING ──payment.refunded──► REFUNDED   (Stage 4)
 * </pre>
 *
 * CONFIRMING is not in the README's first draft: it's the short moment where
 * the money is taken but inventory hasn't yet turned the hold into a sale.
 * It needs its own status because the timeout sweeper must NOT expire it
 * (the customer has paid; inventory accepts a slightly late confirm).
 *
 * REFUND_PENDING exists for the same reason: between "customer cancelled" and
 * "the bank gave the money back" there can be minutes (bank down, reconciler
 * retrying), and the customer should see that the refund is under way.
 */
public enum BookingStatus {

    PENDING, SEATS_HELD, PAYMENT_PENDING, CONFIRMING, CONFIRMED, REFUND_PENDING, REFUNDED, FAILED, CANCELLED, EXPIRED;

    private static final Map<BookingStatus, Set<BookingStatus>> ALLOWED = Map.of(
            PENDING, EnumSet.of(SEATS_HELD, FAILED, CANCELLED, EXPIRED),
            SEATS_HELD, EnumSet.of(PAYMENT_PENDING, CANCELLED, EXPIRED),
            PAYMENT_PENDING, EnumSet.of(CONFIRMING, CANCELLED, EXPIRED),
            CONFIRMING, EnumSet.of(CONFIRMED, FAILED),
            CONFIRMED, EnumSet.of(REFUND_PENDING),
            REFUND_PENDING, EnumSet.of(REFUNDED),
            REFUNDED, EnumSet.noneOf(BookingStatus.class),
            FAILED, EnumSet.noneOf(BookingStatus.class),
            CANCELLED, EnumSet.noneOf(BookingStatus.class),
            EXPIRED, EnumSet.noneOf(BookingStatus.class));

    public boolean canMoveTo(BookingStatus next) {
        return ALLOWED.get(this).contains(next);
    }

    /** Final: nothing can happen to the booking any more. */
    public boolean isFinal() {
        return ALLOWED.get(this).isEmpty();
    }

    /** Over, and the customer gets no tickets: anything still held for it must be given back. */
    public boolean endedWithoutTickets() {
        return this == FAILED || this == CANCELLED || this == EXPIRED || this == REFUND_PENDING || this == REFUNDED;
    }
}
