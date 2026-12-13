package dev.flashseat.booking.service;

import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.UUID;

import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import dev.flashseat.booking.api.dto.BookingPage;
import dev.flashseat.booking.api.dto.BookingResponse;
import dev.flashseat.booking.api.dto.CreateBookingRequest;
import dev.flashseat.booking.config.BookingProperties;
import dev.flashseat.booking.domain.Booking;
import dev.flashseat.booking.domain.BookingStatus;
import dev.flashseat.booking.repository.BookingRepository;
import dev.flashseat.booking.saga.SagaMessages;
import dev.flashseat.common.error.BusinessRuleException;
import dev.flashseat.common.error.ConflictException;
import dev.flashseat.common.error.ForbiddenException;
import dev.flashseat.common.error.ResourceNotFoundException;
import dev.flashseat.common.security.CurrentUser;

/**
 * What customers can do with bookings over HTTP. Each command saves the
 * booking change AND writes the resulting saga message to the outbox in ONE
 * transaction ({@code @Transactional}): there is no moment where the booking
 * says "payment pending" but the payment request was never sent.
 *
 * <p>Nothing here waits for another service. Inventory and payment answer
 * asynchronously; the client follows along with GET /api/bookings/{id}.
 */
@Service
public class BookingService {

    private static final int MAX_PAGE_SIZE = 50;

    private final BookingRepository bookings;
    private final SagaMessages messages;
    private final BookingProperties properties;
    private final Clock clock;

    public BookingService(BookingRepository bookings, SagaMessages messages, BookingProperties properties,
                          Clock clock) {
        this.bookings = bookings;
        this.messages = messages;
        this.properties = properties;
        this.clock = clock;
    }

    /** Starts the saga: PENDING + "inventory, please hold these seats". */
    @Transactional
    public BookingResponse create(CreateBookingRequest request, CurrentUser user) {
        if (request.seatIds().size() > properties.maxSeatsPerBooking()) {
            throw new BusinessRuleException("too-many-seats", "Too many seats",
                    "At most " + properties.maxSeatsPerBooking() + " seats per booking");
        }
        if (new HashSet<>(request.seatIds()).size() != request.seatIds().size()) {
            throw new BusinessRuleException("duplicate-seats", "Duplicate seats", "The same seat was selected twice");
        }
        Booking booking = Booking.create(UUID.randomUUID(), user.userId(), request.showId(), request.seatIds(),
                clock.instant());
        bookings.save(booking);
        messages.holdSeats(booking);
        return BookingResponse.from(booking);
    }

    @Transactional(readOnly = true)
    public BookingResponse get(UUID bookingId, CurrentUser user) {
        return BookingResponse.from(findVisible(bookingId, user));
    }

    @Transactional(readOnly = true)
    public BookingPage mine(CurrentUser user, int page, int size) {
        PageRequest pageRequest = PageRequest.of(Math.max(page, 0), Math.clamp(size, 1, MAX_PAGE_SIZE));
        return BookingPage.from(bookings.findByUserIdOrderByCreatedAtDesc(user.userId(), pageRequest));
    }

    /**
     * The customer wants to pay: "payment service, please charge them".
     * Only the owner can pay, only once, and only while enough hold time is left.
     */
    @Transactional
    public BookingResponse pay(UUID bookingId, String cardToken, CurrentUser user) {
        Booking booking = findVisible(bookingId, user);
        if (!booking.isOwnedBy(user.userId())) {
            // Only reachable by an admin (others got 404 above), so 403 reveals nothing
            throw new ForbiddenException("not-your-booking", "Not your booking",
                    "Only the customer who made the booking can pay for it");
        }
        if (booking.getStatus() != BookingStatus.SEATS_HELD) {
            throw new ConflictException("booking-not-payable", "Booking can't be paid now",
                    "The booking is " + booking.getStatus() + "; payment is possible only when it is SEATS_HELD");
        }
        Instant now = clock.instant();
        if (booking.holdExpired(now.plus(properties.paymentCutoff()))) {
            throw new ConflictException("hold-expiring", "Seat hold is about to expire",
                    "Less than " + properties.paymentCutoff().toSeconds()
                            + " seconds of the hold are left. Please start a new booking.");
        }
        booking.paymentRequested(now);
        messages.requestPayment(booking, cardToken);
        return BookingResponse.from(booking);
    }

    /**
     * Cancel a booking.
     * <ul>
     *   <li>PENDING / SEATS_HELD (not paid yet): CANCELLED + release the seats.</li>
     *   <li>CONFIRMED (paid): REFUND_PENDING + put the BOOKED seats back on sale +
     *       ask payment for a refund. payment.refunded later makes it REFUNDED.</li>
     *   <li>PAYMENT_PENDING / CONFIRMING: refused. The money is in flight and its
     *       outcome is in payment's hands; the customer can cancel once it's CONFIRMED.</li>
     *   <li>Already CANCELLED / REFUND_PENDING / REFUNDED: returned as is, so a
     *       retried cancel is harmless (no second refund).</li>
     * </ul>
     */
    @Transactional
    public BookingResponse cancel(UUID bookingId, CurrentUser user) {
        Booking booking = findVisible(bookingId, user);
        String reason = user.admin() && !booking.isOwnedBy(user.userId()) ? "CANCELLED_BY_ADMIN" : "CANCELLED_BY_USER";
        Instant now = clock.instant();
        switch (booking.getStatus()) {
            case CANCELLED, REFUND_PENDING, REFUNDED -> {
                return BookingResponse.from(booking);
            }
            case PENDING, SEATS_HELD -> {
                booking.cancel(reason, now);
                messages.releaseSeats(booking, "CANCELLED");
                messages.announceCancelled(booking);
            }
            case CONFIRMED -> {
                booking.refundRequested(reason, now);
                messages.releaseBookedSeats(booking, "CANCELLED_AFTER_PAYMENT");
                messages.refund(booking, booking.getPaymentId(), booking.getTotalPaise(), reason);
                // announceCancelled waits for payment.refunded: the email should say
                // "your money is back", not "your money will probably come back"
            }
            default -> throw new ConflictException("booking-not-cancellable", "Booking can't be cancelled now",
                    "The booking is " + booking.getStatus() + "; it can't be cancelled while payment is in progress"
                            + " or after it has ended");
        }
        return BookingResponse.from(booking);
    }

    /**
     * Owner or admin. Anyone else gets 404, not 403: a 403 would confirm that
     * the booking id exists, which leaks information.
     */
    private Booking findVisible(UUID bookingId, CurrentUser user) {
        return bookings.findById(bookingId)
                .filter(booking -> booking.isOwnedBy(user.userId()) || user.admin())
                .orElseThrow(() -> new ResourceNotFoundException("Booking", bookingId));
    }
}
