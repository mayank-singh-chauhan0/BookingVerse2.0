package dev.flashseat.inventory.messaging;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import dev.flashseat.common.error.BusinessRuleException;
import dev.flashseat.common.event.SagaEvents.BookingConfirm;
import dev.flashseat.common.event.SagaEvents.BookingCreated;
import dev.flashseat.common.event.SagaEvents.HoldFailure;
import dev.flashseat.common.event.SagaEvents.SeatsBookFailed;
import dev.flashseat.common.event.SagaEvents.SeatsBooked;
import dev.flashseat.common.event.SagaEvents.SeatsHeld;
import dev.flashseat.common.event.SagaEvents.SeatsHoldFailed;
import dev.flashseat.common.event.SagaEvents.SeatsRelease;
import dev.flashseat.common.event.SagaEvents.SeatsReleased;
import dev.flashseat.common.event.Topics;
import dev.flashseat.common.outbox.OutboxWriter;
import dev.flashseat.inventory.seat.domain.ShowSeat;
import dev.flashseat.inventory.seat.repository.SaleWindowRepository;
import dev.flashseat.inventory.seat.repository.SaleWindowRepository.SaleWindow;
import dev.flashseat.inventory.seat.repository.ShowSeatRepository;
import dev.flashseat.inventory.seat.service.SeatBookingService;
import dev.flashseat.inventory.seat.service.SeatHoldService;

/**
 * Inventory's part of the booking saga: carries out booking-service's commands
 * and writes the reply to the outbox.
 *
 * <p><b>Every method runs inside the inbox transaction</b> opened by
 * {@link BookingEventsListener}. The seat changes, the "already processed"
 * record and the outbox reply are committed together, or not at all (and then
 * Kafka redelivers the command and we try again).
 *
 * <p><b>Business "no" is a reply, not an exception.</b> Seats taken, sale not
 * open, invalid request: these are normal outcomes that booking-service must
 * hear about, so they become a {@code seats.hold-failed} / {@code seats.book-failed}
 * event. Exceptions are kept for TECHNICAL failures (database down), where
 * retrying makes sense.
 *
 * <p>Replies are keyed by bookingId, so all replies about one booking land on
 * the same partition, in order (within each topic).
 */
@Component
public class BookingCommandHandler {

    private static final Logger log = LoggerFactory.getLogger(BookingCommandHandler.class);

    private final SeatHoldService seatHoldService;
    private final SeatBookingService seatBookingService;
    private final ShowSeatRepository showSeatRepository;
    private final SaleWindowRepository saleWindowRepository;
    private final OutboxWriter outboxWriter;
    private final Clock clock;

    public BookingCommandHandler(SeatHoldService seatHoldService, SeatBookingService seatBookingService,
                                 ShowSeatRepository showSeatRepository, SaleWindowRepository saleWindowRepository,
                                 OutboxWriter outboxWriter, Clock clock) {
        this.seatHoldService = seatHoldService;
        this.seatBookingService = seatBookingService;
        this.showSeatRepository = showSeatRepository;
        this.saleWindowRepository = saleWindowRepository;
        this.outboxWriter = outboxWriter;
        this.clock = clock;
    }

    /** booking.created → try to hold the seats → seats.held or seats.hold-failed. */
    public void onBookingCreated(BookingCreated command) {
        Optional<String> refusal = checkSaleWindow(command.showId());
        if (refusal.isPresent()) {
            holdFailed(command, refusal.get(), "Seats can't be booked for this show right now");
            return;
        }

        boolean held;
        try {
            held = seatHoldService.hold(command.showId(), command.seatIds(), command.bookingId());
        } catch (BusinessRuleException e) {
            // e.g. 7 seats or a duplicate seat. booking-service validates this too,
            // but inventory never trusts a message blindly.
            holdFailed(command, HoldFailure.INVALID_REQUEST, e.getMessage());
            return;
        }
        if (!held) {
            holdFailed(command, HoldFailure.SEATS_UNAVAILABLE, "At least one of the selected seats is taken");
            return;
        }

        // Read the rows back for the prices and the exact hold expiry. Prices come
        // from inventory's copy of the seat data, never from the customer's request.
        Map<UUID, ShowSeat> rows = showSeatRepository
                .findByIdShowIdAndIdSeatIdIn(command.showId(), command.seatIds()).stream()
                .collect(Collectors.toMap(seat -> seat.getId().seatId(), Function.identity()));
        List<SeatsHeld.HeldSeat> heldSeats = command.seatIds().stream()
                .map(seatId -> new SeatsHeld.HeldSeat(seatId, rows.get(seatId).getPricePaise()))
                .toList();
        Instant heldUntil = rows.values().stream()
                .map(ShowSeat::getHeldUntil)
                .filter(Objects::nonNull)
                .min(Comparator.naturalOrder())
                .orElseThrow();

        outboxWriter.write(Topics.SEATS_HELD, command.bookingId().toString(),
                new SeatsHeld(command.bookingId(), command.showId(), heldSeats, heldUntil));
        log.info("Booking {}: held {} seat(s) of show {} until {}", command.bookingId(), heldSeats.size(),
                command.showId(), heldUntil);
    }

    /** booking.confirm (payment done) → HELD becomes BOOKED → seats.booked or seats.book-failed. */
    public void onBookingConfirm(BookingConfirm command) {
        String key = command.bookingId().toString();
        if (seatBookingService.confirm(command.showId(), command.seatIds(), command.bookingId())) {
            outboxWriter.write(Topics.SEATS_BOOKED, key,
                    new SeatsBooked(command.bookingId(), command.showId(), command.seatIds()));
            log.info("Booking {}: {} seat(s) of show {} are now BOOKED", command.bookingId(),
                    command.seatIds().size(), command.showId());
        } else {
            outboxWriter.write(Topics.SEATS_BOOK_FAILED, key,
                    new SeatsBookFailed(command.bookingId(), command.showId(), "SEATS_NO_LONGER_HELD"));
        }
    }

    /**
     * seats.release (booking cancelled, failed or expired) → free the seats.
     * Only seats still HELD by this booking are touched, so a late or repeated
     * release can never free a seat that someone else holds or has bought.
     *
     * <p>Exception: {@code includeBooked=true} (a CONFIRMED booking was cancelled
     * and refunded) also frees the seats this booking had BOOKED. That's an
     * explicit flag, never the default, so an ordinary late release still can't
     * undo a sale.
     */
    public void onSeatsRelease(SeatsRelease command) {
        int released = command.releasesBookedSeats()
                ? seatBookingService.unbook(command.showId(), command.seatIds(), command.bookingId())
                : seatHoldService.release(command.showId(), command.seatIds(), command.bookingId());
        log.info("Booking {}: released {} of {} seat(s) ({})", command.bookingId(), released,
                command.seatIds().size(), command.reason());
        if (released > 0) {
            // Keyed by showId: seat-map updates for one show stay in order (Stage 5 SSE)
            outboxWriter.write(Topics.SEATS_RELEASED, command.showId().toString(),
                    new SeatsReleased(command.showId(), command.bookingId(), command.seatIds(), command.reason()));
        }
    }

    /** @return the HoldFailure reason if the show can't be booked right now, empty if it can */
    private Optional<String> checkSaleWindow(UUID showId) {
        Optional<SaleWindow> window = saleWindowRepository.find(showId);
        if (window.isEmpty()) {
            return Optional.of(HoldFailure.UNKNOWN_SHOW);
        }
        Instant now = clock.instant();
        if (window.get().notOpenYet(now)) {
            return Optional.of(HoldFailure.SALE_NOT_OPEN);
        }
        if (window.get().closed(now)) {
            return Optional.of(HoldFailure.SALE_CLOSED);
        }
        return Optional.empty();
    }

    private void holdFailed(BookingCreated command, String reason, String detail) {
        outboxWriter.write(Topics.SEATS_HOLD_FAILED, command.bookingId().toString(),
                new SeatsHoldFailed(command.bookingId(), command.showId(), reason, detail));
        log.info("Booking {}: hold refused ({})", command.bookingId(), reason);
    }
}
