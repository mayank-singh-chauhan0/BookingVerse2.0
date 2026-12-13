package dev.flashseat.booking.saga;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import dev.flashseat.booking.domain.Booking;
import dev.flashseat.booking.domain.BookingStatus;
import dev.flashseat.booking.repository.BookingRepository;
import dev.flashseat.common.event.SagaEvents.PaymentFailed;
import dev.flashseat.common.event.SagaEvents.PaymentRefunded;
import dev.flashseat.common.event.SagaEvents.PaymentSucceeded;
import dev.flashseat.common.event.SagaEvents.SeatsBookFailed;
import dev.flashseat.common.event.SagaEvents.SeatsBooked;
import dev.flashseat.common.event.SagaEvents.SeatsHeld;
import dev.flashseat.common.event.SagaEvents.SeatsHoldFailed;

/**
 * The orchestrator's brain: one method per reply, deciding the next step.
 *
 * <p>Every method runs inside the inbox transaction opened by
 * {@link SagaEventsListener}: the booking change, the outgoing messages
 * (outbox) and the "processed" record commit together.
 *
 * <p><b>Rule #1: always check the booking's CURRENT status before acting.</b>
 * Replies can arrive late, twice (as different events), or in a surprising
 * order: Kafka only orders messages within one partition of ONE topic, and
 * seats.held and payment.succeeded are different topics. So every method
 * starts with "is this reply still relevant?", and an irrelevant reply is
 * either ignored or compensated, never applied blindly.
 *
 * <p><b>Rule #2: money we can't use goes back.</b> Whenever a payment succeeds
 * for a booking that can no longer be fulfilled, a refund is requested.
 */
@Component
public class BookingSaga {

    private static final Logger log = LoggerFactory.getLogger(BookingSaga.class);

    private final BookingRepository bookings;
    private final SagaMessages messages;
    private final Clock clock;

    public BookingSaga(BookingRepository bookings, SagaMessages messages, Clock clock) {
        this.bookings = bookings;
        this.messages = messages;
        this.clock = clock;
    }

    /** Inventory held the seats: record prices and the deadline; the customer can now pay. */
    public void onSeatsHeld(SeatsHeld event) {
        Optional<Booking> found = find(event.bookingId(), "seats.held");
        if (found.isEmpty()) {
            return;
        }
        Booking booking = found.get();
        if (booking.getStatus() == BookingStatus.PENDING) {
            Map<UUID, Long> prices = event.seats().stream()
                    .collect(Collectors.toMap(SeatsHeld.HeldSeat::seatId, SeatsHeld.HeldSeat::pricePaise));
            booking.seatsHeld(prices, event.heldUntil(), now());
            log.info("Booking {}: seats held until {}, total {} paise", booking.getId(), event.heldUntil(),
                    booking.getTotalPaise());
        } else if (booking.getStatus().endedWithoutTickets()) {
            // Too late: the customer cancelled (or we gave up) while inventory was
            // still holding. The cancel's own seats.release may have reached
            // inventory BEFORE the hold (different topics, no ordering), so
            // release again now, or the seats would stay blocked until they expire.
            messages.releaseSeats(booking, "LATE_HOLD_FOR_" + booking.getStatus());
            log.info("Booking {}: late seats.held for a {} booking, releasing", booking.getId(),
                    booking.getStatus());
        }
        // Any other status: a duplicate reply we've already applied. Nothing to do.
    }

    public void onSeatsHoldFailed(SeatsHoldFailed event) {
        Optional<Booking> found = find(event.bookingId(), "seats.hold-failed");
        if (found.isEmpty() || found.get().getStatus() != BookingStatus.PENDING) {
            return;
        }
        Booking booking = found.get();
        booking.holdFailed(event.reason(), now());
        messages.announceCancelled(booking);
        log.info("Booking {}: seats could not be held ({})", booking.getId(), event.reason());
    }

    /**
     * The money is taken. Normally: ask inventory to make the seats BOOKED.
     * In every other situation the money can't buy anything: refund it.
     */
    public void onPaymentSucceeded(PaymentSucceeded event) {
        Optional<Booking> found = find(event.bookingId(), "payment.succeeded");
        if (found.isEmpty()) {
            return;
        }
        Booking booking = found.get();
        Instant now = now();

        switch (booking.getStatus()) {
            case PAYMENT_PENDING -> {
                if (booking.holdExpired(now)) {
                    // Paid, but too late: the hold is gone (the sweeper just hasn't
                    // noticed yet). Give up the booking AND the money.
                    booking.expire("PAID_AFTER_HOLD_EXPIRED", now);
                    messages.releaseSeats(booking, "EXPIRED");
                    refund(booking, event, "PAID_AFTER_HOLD_EXPIRED");
                    messages.announceCancelled(booking);
                } else {
                    booking.paymentSucceeded(event.paymentId(), now);
                    messages.confirmSeats(booking);
                    log.info("Booking {}: paid ({}), confirming seats", booking.getId(), event.paymentId());
                }
            }
            case CONFIRMING, CONFIRMED, REFUND_PENDING, REFUNDED -> {
                // These bookings were already paid by booking.getPaymentId()
                if (!event.paymentId().equals(booking.getPaymentId())) {
                    // A SECOND successful charge for an already-paid booking: refund it
                    refund(booking, event, "DUPLICATE_PAYMENT");
                }
                // Same paymentId: a duplicate of the reply we already applied. Ignore.
            }
            default ->
                // EXPIRED, CANCELLED, FAILED (or a payment nobody asked for):
                // the README's "payment arrives after the hold expired" case.
                refund(booking, event, "BOOKING_" + booking.getStatus());
        }
    }

    public void onPaymentFailed(PaymentFailed event) {
        Optional<Booking> found = find(event.bookingId(), "payment.failed");
        if (found.isEmpty() || found.get().getStatus() != BookingStatus.PAYMENT_PENDING) {
            return;
        }
        Booking booking = found.get();
        // Compensation: undo the earlier step (the seat hold)
        booking.cancel("PAYMENT_FAILED: " + event.reason(), now());
        messages.releaseSeats(booking, "PAYMENT_FAILED");
        messages.announceCancelled(booking);
        log.info("Booking {}: payment failed ({}), seats released", booking.getId(), event.reason());
    }

    public void onSeatsBooked(SeatsBooked event) {
        Optional<Booking> found = find(event.bookingId(), "seats.booked");
        if (found.isEmpty() || found.get().getStatus() != BookingStatus.CONFIRMING) {
            return;
        }
        Booking booking = found.get();
        booking.confirmed(now());
        messages.announceConfirmed(booking);
        log.info("Booking {}: CONFIRMED", booking.getId());
    }

    /** Paid, but inventory couldn't book the seats (rare: see SeatsBookFailed). Refund. */
    public void onSeatsBookFailed(SeatsBookFailed event) {
        Optional<Booking> found = find(event.bookingId(), "seats.book-failed");
        if (found.isEmpty() || found.get().getStatus() != BookingStatus.CONFIRMING) {
            return;
        }
        Booking booking = found.get();
        booking.fail("SEATS_NOT_BOOKABLE: " + event.reason(), now());
        messages.refund(booking, booking.getPaymentId(), booking.getTotalPaise(), "SEATS_NOT_BOOKABLE");
        messages.announceCancelled(booking);
        log.warn("Booking {}: paid but seats could not be booked ({}), refund requested", booking.getId(),
                event.reason());
    }

    /**
     * The bank gave money back. If it's the refund of a cancelled CONFIRMED
     * booking, the booking is now REFUNDED and the customer is told. Any other
     * refund (a duplicate charge, a payment that arrived too late) changes
     * nothing about the booking: it only goes into the history, for support.
     */
    public void onPaymentRefunded(PaymentRefunded event) {
        Optional<Booking> found = find(event.bookingId(), "payment.refunded");
        if (found.isEmpty()) {
            return;
        }
        Booking booking = found.get();
        Instant now = now();
        if (booking.getStatus() == BookingStatus.REFUND_PENDING
                && event.paymentId().equals(booking.getPaymentId())) {
            booking.refunded(event.refundId(), now);
            messages.announceCancelled(booking);
            log.info("Booking {}: REFUNDED ({} paise, refund {})", booking.getId(), event.amountPaise(),
                    event.refundId());
        } else {
            booking.note("payment " + event.paymentId() + " refunded (" + event.amountPaise() + " paise, refund "
                    + event.refundId() + ")", now);
        }
    }

    private void refund(Booking booking, PaymentSucceeded event, String reason) {
        messages.refund(booking, event.paymentId(), event.amountPaise(), reason);
        booking.note("refund of payment " + event.paymentId() + " requested: " + reason, now());
        log.warn("Booking {} ({}): refunding payment {} ({})", booking.getId(), booking.getStatus(),
                event.paymentId(), reason);
    }

    private Optional<Booking> find(UUID bookingId, String eventName) {
        Optional<Booking> booking = bookings.findById(bookingId);
        if (booking.isEmpty()) {
            log.warn("Ignoring {} for unknown booking {}", eventName, bookingId);
        }
        return booking;
    }

    private Instant now() {
        return clock.instant();
    }
}
