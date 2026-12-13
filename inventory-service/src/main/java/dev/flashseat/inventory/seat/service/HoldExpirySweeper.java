package dev.flashseat.inventory.seat.service;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import dev.flashseat.common.event.SagaEvents.SeatsReleased;
import dev.flashseat.common.event.Topics;
import dev.flashseat.common.outbox.OutboxWriter;
import dev.flashseat.inventory.redis.SeatLockScripts;
import dev.flashseat.inventory.seat.domain.SeatStatus;
import dev.flashseat.inventory.seat.stream.SeatsChanged;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;

/**
 * Resets seats whose hold ran out (HELD with held_until in the past → AVAILABLE)
 * and announces them with {@code seats.released}.
 *
 * <p>Correctness doesn't depend on this job: a hold is ALREADY treated as free
 * once it's expired (the hold UPDATE accepts it, the seat map shows it as
 * available). The sweeper keeps the table tidy and, more importantly, emits
 * the events: seats.released on Kafka, and a SeatsChanged for the live seat map
 * (Stage 5), so browsers see the seat free up without waiting for someone to try it.
 *
 * <p><b>Several instances:</b> {@code @SchedulerLock} makes only one instance
 * run it at a time; {@code FOR UPDATE SKIP LOCKED} additionally skips rows
 * that a concurrent transaction (e.g. a hold or a confirm) has locked, so the
 * sweeper never waits on, or fights with, live traffic.
 */
@Component
public class HoldExpirySweeper {

    private static final Logger log = LoggerFactory.getLogger(HoldExpirySweeper.class);

    /**
     * One statement: pick a batch of expired holds (oldest first) and free them.
     * RETURNING gives us exactly which rows changed, with the booking they belonged to.
     */
    private static final String RELEASE_EXPIRED = """
            WITH expired AS (
                SELECT show_id, seat_id, booking_id
                  FROM show_seat
                 WHERE status = 'HELD' AND held_until < ?
                 ORDER BY held_until
                 LIMIT ?
                   FOR UPDATE SKIP LOCKED
            )
            UPDATE show_seat s
               SET status = 'AVAILABLE', booking_id = NULL, held_until = NULL, version = s.version + 1
              FROM expired e
             WHERE s.show_id = e.show_id AND s.seat_id = e.seat_id
            RETURNING e.show_id, e.seat_id, e.booking_id
            """;

    private record ExpiredSeat(UUID showId, UUID seatId, UUID bookingId) {
    }

    private record ShowBooking(UUID showId, UUID bookingId) {
    }

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final OutboxWriter outboxWriter;
    private final SeatLockScripts locks;
    private final ApplicationEventPublisher events;
    private final Clock clock;
    private final int batchSize;

    public HoldExpirySweeper(JdbcTemplate jdbcTemplate, TransactionTemplate transactionTemplate,
                             OutboxWriter outboxWriter, SeatLockScripts locks, ApplicationEventPublisher events,
                             Clock clock,
                             @Value("${flashseat.inventory.sweep-batch-size:500}") int batchSize) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.outboxWriter = outboxWriter;
        this.locks = locks;
        this.events = events;
        this.clock = clock;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${flashseat.inventory.sweep-interval-ms:30000}")
    @SchedulerLock(name = "inventory-hold-expiry-sweeper")
    public void sweep() {
        int total = 0;
        int released;
        // Keep going while full batches come back: a big flash sale can leave thousands of expired holds
        do {
            released = sweepOneBatch();
            total += released;
        } while (released == batchSize);
        if (total > 0) {
            log.info("Released {} seat(s) whose hold had expired", total);
        }
    }

    /** @return how many seats were released in this batch */
    int sweepOneBatch() {
        Map<ShowBooking, List<UUID>> released = transactionTemplate.execute(tx -> {
            List<ExpiredSeat> rows = jdbcTemplate.query(RELEASE_EXPIRED,
                    (rs, rowNum) -> new ExpiredSeat(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                            rs.getObject(3, UUID.class)),
                    Timestamp.from(clock.instant()), batchSize);

            // One seats.released event per (show, booking), not one per seat
            Map<ShowBooking, List<UUID>> byBooking = new LinkedHashMap<>();
            for (ExpiredSeat row : rows) {
                byBooking.computeIfAbsent(new ShowBooking(row.showId(), row.bookingId()), k -> new ArrayList<>())
                        .add(row.seatId());
            }
            byBooking.forEach((group, seatIds) -> outboxWriter.write(Topics.SEATS_RELEASED,
                    group.showId().toString(),
                    new SeatsReleased(group.showId(), group.bookingId(), seatIds, "HOLD_EXPIRED")));
            return byBooking;
        });

        // After the commit: tidy Redis. Those keys have normally expired by now
        // (same TTL), and releaseOwned only deletes keys still owned by that
        // booking, so this can never free a seat someone else just took.
        int count = 0;
        for (Map.Entry<ShowBooking, List<UUID>> entry : released.entrySet()) {
            locks.releaseOwned(entry.getKey().showId(), entry.getValue(), entry.getKey().bookingId());
            // RETURNING told us exactly which seats were freed: the live seat map gets precise news
            events.publishEvent(new SeatsChanged(entry.getKey().showId(), entry.getValue(), SeatStatus.AVAILABLE));
            count += entry.getValue().size();
        }
        return count;
    }
}
