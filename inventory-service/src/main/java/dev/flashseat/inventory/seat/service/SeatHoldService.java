package dev.flashseat.inventory.seat.service;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import dev.flashseat.common.error.BusinessRuleException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import dev.flashseat.inventory.config.InventoryProperties;
import dev.flashseat.inventory.redis.SeatLockScripts;
import dev.flashseat.inventory.seat.domain.SeatStatus;
import dev.flashseat.inventory.seat.repository.ShowSeatRepository;
import dev.flashseat.inventory.seat.stream.SeatsChanged;

/**
 * Holds and releases seats. This class is where "no seat is ever sold twice"
 * is enforced, with two layers:
 *
 * <ol>
 *   <li><b>Redis (Lua script)</b>: fast and atomic. In a flash sale, hundreds
 *       of requests hit the same seats in the same second. Redis turns all but
 *       one of them away in microseconds, without touching the database.</li>
 *   <li><b>PostgreSQL (conditional UPDATE)</b>: the source of truth. Only the
 *       winners from step 1 get here. If Redis was ever wrong (it lost data on
 *       a restart, someone flushed it), the database still refuses to give one
 *       seat to two bookings.</li>
 * </ol>
 *
 * <p>Both layers are all-or-nothing: you get every seat you asked for, or none.
 */
@Service
public class SeatHoldService {

    private static final Logger log = LoggerFactory.getLogger(SeatHoldService.class);

    private final SeatLockScripts locks;
    private final ShowSeatRepository showSeatRepository;
    private final TransactionTemplate transactionTemplate;
    private final InventoryProperties properties;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    // flashseat.seat.hold.attempts{result=...}: how the two layers are doing.
    // In a flash sale "redis_conflict" should dwarf everything: that's layer 1
    // absorbing the crowd. "db_conflict" above zero means Redis and the database
    // disagreed (Redis lost data?), so it's worth a look.
    private final Counter held;
    private final Counter redisConflicts;
    private final Counter dbConflicts;

    public SeatHoldService(SeatLockScripts locks, ShowSeatRepository showSeatRepository,
                           TransactionTemplate transactionTemplate, InventoryProperties properties,
                           ApplicationEventPublisher events, Clock clock, MeterRegistry meters) {
        this.locks = locks;
        this.showSeatRepository = showSeatRepository;
        this.transactionTemplate = transactionTemplate;
        this.properties = properties;
        this.events = events;
        this.clock = clock;
        // Registered up front, so every series exists (at 0) before the first sale.
        // A series that only appears mid-sale makes rate() miss its first increments.
        this.held = holdAttempts(meters, "held");
        this.redisConflicts = holdAttempts(meters, "redis_conflict");
        this.dbConflicts = holdAttempts(meters, "db_conflict");
    }

    private static Counter holdAttempts(MeterRegistry meters, String result) {
        return Counter.builder("flashseat.seat.hold.attempts")
                .description("Seat hold attempts by outcome")
                .tag("result", result)
                .register(meters);
    }

    /**
     * Tries to hold all {@code seatIds} of {@code showId} for {@code bookingId}.
     *
     * @return true if every seat is now held for this booking; false if at
     *         least one seat was taken (and then nothing was changed)
     */
    public boolean hold(UUID showId, Collection<UUID> seatIds, UUID bookingId) {
        List<UUID> seats = validate(seatIds);

        // ---- Layer 1: Redis. Losers stop here, cheaply. ----
        if (!locks.holdAll(showId, seats, bookingId, properties.holdTtl())) {
            redisConflicts.increment();
            return false;
        }

        // ---- Layer 2: the database ----
        // TransactionTemplate makes the transaction boundary visible right here.
        // Called on its own (tests), it opens a transaction just for this. Called
        // from the Kafka handler (Stage 3), it JOINS the handler's transaction, so
        // the hold, the inbox record and the outbox reply commit together.
        boolean stored = false;
        try {
            stored = Boolean.TRUE.equals(transactionTemplate.execute(tx -> {
                Instant now = clock.instant();
                int updated = showSeatRepository.holdSeats(showId, seats, bookingId,
                        now.plus(properties.holdTtl()), now);
                if (updated != seats.size()) {
                    // Some seat was not free in the DB. Undo OUR partial update with a
                    // compensating UPDATE, in this same transaction.
                    //
                    // Why not tx.setRollbackOnly() (as in Stage 2)? In a JOINED
                    // transaction that marks the WHOLE outer transaction rollback-only:
                    // the caller's "seats.hold-failed" outbox reply and inbox record
                    // would be thrown away too, and its commit would fail with
                    // UnexpectedRollbackException. An explicit undo keeps this method
                    // safe to call inside someone else's transaction.
                    showSeatRepository.releaseSeats(showId, seats, bookingId);
                    return false;
                }
                return true;
            }));
            if (!stored) {
                // Redis said yes, the database said no. Should be rare: it means
                // Redis lost a hold (restart, flush) or a seat id doesn't exist
                // for this show. The database caught it: this is the safety net working.
                log.warn("Redis granted seats {} of show {} to booking {}, but the database refused. Rolled back.",
                        seats, showId, bookingId);
                dbConflicts.increment();
            } else {
                held.increment();
                // For the live seat map. Delivered after the surrounding transaction commits (SeatChangeRelay)
                events.publishEvent(new SeatsChanged(showId, seats, SeatStatus.HELD));
            }
            return stored;
        } finally {
            // Whatever went wrong in layer 2 (refusal OR exception), take back the
            // Redis holds, or those seats would look taken for the next 7 minutes.
            if (!stored) {
                locks.releaseOwned(showId, seats, bookingId);
            }
        }
    }

    /**
     * Releases seats held by {@code bookingId}. Seats held by anyone else are
     * left alone, so a late or duplicated release message is harmless.
     *
     * @return how many seats were released in the database
     */
    public int release(UUID showId, Collection<UUID> seatIds, UUID bookingId) {
        List<UUID> seats = List.copyOf(new HashSet<>(seatIds));
        // Database first (the truth). If the Redis step then failed, the key would
        // just expire on its own: the seat looks held a little longer than needed,
        // which is safe. The opposite order could briefly show a seat as free in
        // Redis while the DB still has it held; also safe (layer 2 refuses), but noisier.
        Integer released = transactionTemplate.execute(tx ->
                showSeatRepository.releaseSeats(showId, seats, bookingId));
        locks.releaseOwned(showId, seats, bookingId);
        int count = released == null ? 0 : released;
        publishReleased(events, showId, seats, count);
        return count;
    }

    /**
     * Seat-map update after a release. All requested seats freed: say exactly
     * that. Only some (the others weren't this booking's any more): we don't know
     * WHICH, so ask clients to reload rather than guess.
     */
    static void publishReleased(ApplicationEventPublisher events, UUID showId, List<UUID> seats, int released) {
        if (released == seats.size()) {
            events.publishEvent(new SeatsChanged(showId, seats, SeatStatus.AVAILABLE));
        } else if (released > 0) {
            events.publishEvent(SeatsChanged.refresh(showId, seats));
        }
    }

    private List<UUID> validate(Collection<UUID> seatIds) {
        if (seatIds == null || seatIds.isEmpty()) {
            throw new BusinessRuleException("no-seats", "No seats selected", "Select at least one seat");
        }
        if (seatIds.size() > properties.maxSeatsPerBooking()) {
            throw new BusinessRuleException("too-many-seats", "Too many seats",
                    "At most " + properties.maxSeatsPerBooking() + " seats per booking");
        }
        if (new HashSet<>(seatIds).size() != seatIds.size()) {
            throw new BusinessRuleException("duplicate-seats", "Duplicate seats", "The same seat was selected twice");
        }
        return List.copyOf(seatIds);
    }
}
