package dev.flashseat.inventory.seat.service;

import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import dev.flashseat.inventory.redis.SeatLockScripts;
import dev.flashseat.inventory.seat.domain.SeatStatus;
import dev.flashseat.inventory.seat.repository.ShowSeatRepository;
import dev.flashseat.inventory.seat.stream.SeatsChanged;

/**
 * The last step of a successful booking: HELD → BOOKED (payment is done).
 * And its undo, for a refunded booking: BOOKED → AVAILABLE.
 */
@Service
public class SeatBookingService {

    private static final Logger log = LoggerFactory.getLogger(SeatBookingService.class);

    private final ShowSeatRepository showSeatRepository;
    private final SeatLockScripts locks;
    private final TransactionTemplate transactionTemplate;
    private final ApplicationEventPublisher events;

    public SeatBookingService(ShowSeatRepository showSeatRepository, SeatLockScripts locks,
                              TransactionTemplate transactionTemplate, ApplicationEventPublisher events) {
        this.showSeatRepository = showSeatRepository;
        this.locks = locks;
        this.transactionTemplate = transactionTemplate;
        this.events = events;
    }

    /**
     * Turns this booking's held seats into booked seats, all or nothing.
     *
     * <p><b>Idempotent:</b> success is judged by "are ALL the seats now BOOKED by
     * this booking?", not by "did my UPDATE change them?". A redelivered confirm
     * (the seats are already BOOKED) therefore succeeds again.
     *
     * <p><b>If it fails</b> (some seat is no longer ours: our hold expired and
     * another booking took it), the customer has already paid. We give back
     * every seat this booking still has, and booking-service refunds the money.
     *
     * @return true if all seats are now BOOKED by {@code bookingId}
     */
    public boolean confirm(UUID showId, List<UUID> seatIds, UUID bookingId) {
        List<UUID> seats = List.copyOf(new HashSet<>(seatIds));
        int[] givenBack = {0};
        boolean confirmed = Boolean.TRUE.equals(transactionTemplate.execute(tx -> {
            showSeatRepository.bookSeats(showId, seats, bookingId);
            if (showSeatRepository.countBookedBy(showId, seats, bookingId) == seats.size()) {
                return true;
            }
            givenBack[0] = showSeatRepository.releaseAllOf(showId, seats, bookingId);
            log.warn("Could not confirm seats {} of show {} for booking {}: not all of them were still held by it. "
                    + "Released the {} seat(s) it still had.", seats, showId, bookingId, givenBack[0]);
            return false;
        }));
        // Redis mirrors the outcome. (If the surrounding transaction later rolls
        // back, the message is redelivered and this runs again, so Redis catches up.)
        if (confirmed) {
            locks.markBooked(showId, seats, bookingId);
            events.publishEvent(new SeatsChanged(showId, seats, SeatStatus.BOOKED));
        } else {
            locks.releaseOwned(showId, seats, bookingId);
            if (givenBack[0] > 0) {
                // Some seats freed, others belong to someone else now: let clients reload
                events.publishEvent(SeatsChanged.refresh(showId, seats));
            }
        }
        return confirmed;
    }

    /**
     * A CONFIRMED booking was cancelled (and is being refunded): its seats go
     * back on sale, HELD or BOOKED. Only seats of THIS booking are touched, so
     * a duplicate message is harmless (the second run finds nothing to free).
     *
     * @return how many seats became AVAILABLE
     */
    public int unbook(UUID showId, List<UUID> seatIds, UUID bookingId) {
        List<UUID> seats = List.copyOf(new HashSet<>(seatIds));
        Integer released = transactionTemplate.execute(tx -> showSeatRepository.releaseAllOf(showId, seats, bookingId));
        // Redis keys of booked seats hold the booking id too, so releaseOwned removes them
        locks.releaseOwned(showId, seats, bookingId);
        int count = released == null ? 0 : released;
        SeatHoldService.publishReleased(events, showId, seats, count);
        return count;
    }
}
