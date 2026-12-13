package dev.flashseat.common.event;

/**
 * Kafka topic names, in one place.
 *
 * <p>A typo in a topic name is a silent bug: the producer writes to one topic,
 * the consumer waits forever on another. Constants turn that into a compile
 * error. (Auto topic creation is also off in our Kafka, so a misspelled topic
 * fails loudly instead of being created by accident.)
 *
 * <p>One topic per event type. Booking topics are keyed by bookingId, so all
 * events of ONE topic for one booking stay in order. There is no ordering
 * ACROSS topics, which is why the saga checks the booking's state before acting
 * on any event (see BookingSaga).
 */
public final class Topics {

    // ---- catalog → inventory (key: showId)
    public static final String SHOW_CREATED = "show.created";

    // ---- booking → inventory (key: bookingId)
    public static final String BOOKING_CREATED = "booking.created";
    public static final String BOOKING_CONFIRM = "booking.confirm";
    public static final String SEATS_RELEASE = "seats.release";

    // ---- inventory → booking (key: bookingId)
    public static final String SEATS_HELD = "seats.held";
    public static final String SEATS_HOLD_FAILED = "seats.hold-failed";
    public static final String SEATS_BOOKED = "seats.booked";
    /** Not in the original README design: confirming seats can fail after payment (see SagaEvents.SeatsBookFailed). */
    public static final String SEATS_BOOK_FAILED = "seats.book-failed";

    // ---- inventory → anyone interested, e.g. the live seat map in Stage 5 (key: showId)
    public static final String SEATS_RELEASED = "seats.released";

    // ---- booking ↔ payment (key: bookingId)
    public static final String PAYMENT_REQUESTED = "payment.requested";
    public static final String PAYMENT_SUCCEEDED = "payment.succeeded";
    public static final String PAYMENT_FAILED = "payment.failed";
    public static final String PAYMENT_REFUND_REQUESTED = "payment.refund-requested";
    public static final String PAYMENT_REFUNDED = "payment.refunded";

    // ---- booking → notification (key: bookingId)
    public static final String BOOKING_CONFIRMED = "booking.confirmed";
    public static final String BOOKING_CANCELLED = "booking.cancelled";

    private Topics() {
    }
}
