package dev.flashseat.booking.saga;

import org.springframework.stereotype.Component;

import dev.flashseat.booking.domain.Booking;
import dev.flashseat.common.event.SagaEvents.BookingCancelled;
import dev.flashseat.common.event.SagaEvents.BookingConfirm;
import dev.flashseat.common.event.SagaEvents.BookingConfirmed;
import dev.flashseat.common.event.SagaEvents.BookingCreated;
import dev.flashseat.common.event.SagaEvents.PaymentRequested;
import dev.flashseat.common.event.SagaEvents.RefundRequested;
import dev.flashseat.common.event.SagaEvents.SeatsRelease;
import dev.flashseat.common.event.Topics;
import dev.flashseat.common.outbox.OutboxWriter;

/**
 * Everything booking-service sends, in one place. Each method writes ONE
 * message to the outbox, so it must be called inside the transaction that
 * changes the booking (OutboxWriter enforces that).
 *
 * <p>All messages are keyed by bookingId: every message about one booking goes
 * to the same partition of its topic, so consumers see them in order.
 */
@Component
public class SagaMessages {

    private final OutboxWriter outbox;

    public SagaMessages(OutboxWriter outbox) {
        this.outbox = outbox;
    }

    /** Inventory: please hold these seats. */
    public void holdSeats(Booking booking) {
        send(Topics.BOOKING_CREATED, booking, new BookingCreated(booking.getId(), booking.getShowId(),
                booking.getUserId(), booking.seatIds()));
    }

    /**
     * Payment: please charge the customer. The card token travels in the
     * message but is NOT stored on the booking: only payment-service keeps it.
     * (A real system would send a payment-provider token here, never a card
     * number; our mock bank's "tokens" are its test card numbers.)
     */
    public void requestPayment(Booking booking, String cardToken) {
        send(Topics.PAYMENT_REQUESTED, booking,
                new PaymentRequested(booking.getId(), booking.getUserId(), booking.getTotalPaise(), cardToken));
    }

    /** Inventory: paid, make the held seats BOOKED. */
    public void confirmSeats(Booking booking) {
        send(Topics.BOOKING_CONFIRM, booking,
                new BookingConfirm(booking.getId(), booking.getShowId(), booking.seatIds()));
    }

    /** Inventory: let the seats go (compensation). Harmless if they aren't held by this booking. */
    public void releaseSeats(Booking booking, String reason) {
        send(Topics.SEATS_RELEASE, booking,
                new SeatsRelease(booking.getId(), booking.getShowId(), booking.seatIds(), reason));
    }

    /**
     * Inventory: a CONFIRMED booking was cancelled, put its BOOKED seats back
     * on sale. A separate flag (not the default) so a late or duplicate
     * ordinary release can never free seats that were paid for.
     */
    public void releaseBookedSeats(Booking booking, String reason) {
        send(Topics.SEATS_RELEASE, booking,
                new SeatsRelease(booking.getId(), booking.getShowId(), booking.seatIds(), reason, true));
    }

    /** Payment: give this money back (compensation). */
    public void refund(Booking booking, String paymentId, long amountPaise, String reason) {
        send(Topics.PAYMENT_REFUND_REQUESTED, booking,
                new RefundRequested(booking.getId(), paymentId, amountPaise, reason));
    }

    /** Notification: "you're going!" */
    public void announceConfirmed(Booking booking) {
        send(Topics.BOOKING_CONFIRMED, booking, new BookingConfirmed(booking.getId(), booking.getUserId(),
                booking.getShowId(), booking.seatIds(), booking.getTotalPaise()));
    }

    /** Notification: the booking ended without tickets. reason = the final status (CANCELLED, EXPIRED, FAILED, REFUNDED). */
    public void announceCancelled(Booking booking) {
        send(Topics.BOOKING_CANCELLED, booking, new BookingCancelled(booking.getId(), booking.getUserId(),
                booking.getShowId(), booking.getStatus().name()));
    }

    private void send(String topic, Booking booking, Object payload) {
        outbox.write(topic, booking.getId().toString(), payload);
    }
}
