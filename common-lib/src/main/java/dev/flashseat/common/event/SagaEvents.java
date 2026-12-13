package dev.flashseat.common.event;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Payloads of every booking-saga event: the CONTRACT between services.
 *
 * <p>They're nested in one class so the whole message vocabulary of the saga
 * can be read on one screen. Each record is the {@code payload} inside an
 * {@link EventEnvelope}. Changing a field here changes a contract that another
 * service depends on, so add fields (old consumers ignore them) rather than
 * renaming or removing them.
 *
 * <pre>
 *  booking ──booking.created──► inventory ──seats.held / seats.hold-failed──► booking
 *  booking ──payment.requested──► payment ──payment.succeeded / failed──► booking
 *  booking ──booking.confirm──► inventory ──seats.booked / seats.book-failed──► booking
 *  booking ──seats.release──► inventory ──seats.released──► (seat map, Stage 5)
 *  booking ──payment.refund-requested──► payment ──payment.refunded──► booking
 *  booking ──booking.confirmed / booking.cancelled──► notification
 * </pre>
 */
public final class SagaEvents {

    private SagaEvents() {
    }

    /** A customer asked for these seats. Inventory: please hold them. */
    public record BookingCreated(UUID bookingId, UUID showId, String userId, List<UUID> seatIds) {
    }

    /**
     * All seats are held until {@code heldUntil}. Carries the prices, so booking
     * can compute the total without calling catalog.
     */
    public record SeatsHeld(UUID bookingId, UUID showId, List<HeldSeat> seats, Instant heldUntil) {

        public record HeldSeat(UUID seatId, long pricePaise) {
        }

        public long totalPaise() {
            return seats.stream().mapToLong(HeldSeat::pricePaise).sum();
        }
    }

    /** Nothing was held (all-or-nothing). {@code reason} is one of {@link HoldFailure}. */
    public record SeatsHoldFailed(UUID bookingId, UUID showId, String reason, String detail) {
    }

    /** Machine-readable reasons for {@link SeatsHoldFailed}. */
    public static final class HoldFailure {
        public static final String SEATS_UNAVAILABLE = "SEATS_UNAVAILABLE";
        public static final String SALE_NOT_OPEN = "SALE_NOT_OPEN";
        public static final String SALE_CLOSED = "SALE_CLOSED";
        public static final String UNKNOWN_SHOW = "UNKNOWN_SHOW";
        public static final String INVALID_REQUEST = "INVALID_REQUEST";

        private HoldFailure() {
        }
    }

    /**
     * Booking → payment: charge this amount to this card.
     *
     * <p>{@code cardToken}: with a real payment provider, the browser hands the
     * card to the PROVIDER and gets back an opaque token; our services only ever
     * see the token, never the card number (that keeps them out of PCI-DSS scope).
     * In FlashSeat the mock bank's test card numbers play the role of tokens.
     */
    public record PaymentRequested(UUID bookingId, String userId, long amountPaise, String cardToken) {
    }

    /** Payment → booking: the money was taken. {@code paymentId} identifies the charge (needed for refunds). */
    public record PaymentSucceeded(UUID bookingId, String paymentId, long amountPaise) {
    }

    public record PaymentFailed(UUID bookingId, String reason) {
    }

    /** Booking → payment: give this money back (e.g. payment arrived after the hold expired). */
    public record RefundRequested(UUID bookingId, String paymentId, long amountPaise, String reason) {
    }

    /** Payment → booking (and notification): the money is back on the customer's card. */
    public record PaymentRefunded(UUID bookingId, String paymentId, long amountPaise, String refundId) {
    }

    /** Booking → inventory: payment done, make the held seats permanently BOOKED. */
    public record BookingConfirm(UUID bookingId, UUID showId, List<UUID> seatIds) {
    }

    public record SeatsBooked(UUID bookingId, UUID showId, List<UUID> seatIds) {
    }

    /**
     * Inventory couldn't turn the hold into a booking: the seats were no longer
     * held by this booking (the hold expired and someone else took a seat in
     * the meantime). Rare, but the customer has PAID, so booking must refund.
     */
    public record SeatsBookFailed(UUID bookingId, UUID showId, String reason) {
    }

    /**
     * Booking → inventory: let these seats go (cancelled, failed or expired booking).
     *
     * @param includeBooked also free seats this booking has BOOKED (a confirmed booking
     *                      cancelled with a refund). Added in Stage 4, so it's a {@code Boolean}:
     *                      a message written before Stage 4 has no such field, and with Jackson 3
     *                      a missing {@code boolean} would fail to parse, while a missing
     *                      {@code Boolean} is simply null (= false). That's how a contract
     *                      grows without breaking messages already in the topic.
     */
    public record SeatsRelease(UUID bookingId, UUID showId, List<UUID> seatIds, String reason, Boolean includeBooked) {

        public SeatsRelease(UUID bookingId, UUID showId, List<UUID> seatIds, String reason) {
            this(bookingId, showId, seatIds, reason, false);
        }

        public boolean releasesBookedSeats() {
            return Boolean.TRUE.equals(includeBooked);
        }
    }

    /** Inventory → anyone: these seats are free again. Keyed by showId (seat map updates). */
    public record SeatsReleased(UUID showId, UUID bookingId, List<UUID> seatIds, String reason) {
    }

    /** Booking → notification: send the "you're going!" email. */
    public record BookingConfirmed(UUID bookingId, String userId, UUID showId, List<UUID> seatIds, long totalPaise) {
    }

    /** Booking → notification. {@code reason}: the final status, e.g. CANCELLED, EXPIRED, FAILED. */
    public record BookingCancelled(UUID bookingId, String userId, UUID showId, String reason) {
    }
}
