package dev.flashseat.inventory.seat.repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import dev.flashseat.inventory.seat.domain.SeatStatus;
import dev.flashseat.inventory.seat.domain.ShowSeat;
import dev.flashseat.inventory.seat.domain.ShowSeatId;

/**
 * Seat rows. Every state change is ONE conditional SQL statement: the WHERE
 * clause says which current state is allowed, and the returned row count says
 * whether it worked. {@code clearAutomatically = true} empties JPA's
 * first-level cache afterwards, so a later read in the same transaction sees
 * the new values, not stale cached entities.
 */
public interface ShowSeatRepository extends JpaRepository<ShowSeat, ShowSeatId> {

    /** All seats of a show, front row first, left to right. ("IdShowId" = the id.showId property.) */
    List<ShowSeat> findByIdShowIdOrderByYAscXAsc(UUID showId);

    List<ShowSeat> findByIdShowIdAndIdSeatIdIn(UUID showId, Collection<UUID> seatIds);

    long countByIdShowIdAndStatus(UUID showId, SeatStatus status);

    /**
     * Layer 2 of seat protection: mark seats HELD, but ONLY if each one is free:
     * AVAILABLE, HELD with an expired hold, or already HELD by this same booking
     * (so a redelivered request succeeds again: idempotent).
     *
     * <p>A "compare-and-set" in one statement. Postgres locks each row while
     * updating it, and re-checks the WHERE clause if another transaction changed
     * the row meanwhile, so two concurrent holds can never both match the same
     * seat. The caller compares the row count with the number of seats asked for.
     */
    @Modifying(clearAutomatically = true)
    @Query(nativeQuery = true, value = """
            UPDATE show_seat
               SET status = 'HELD', booking_id = :bookingId, held_until = :heldUntil, version = version + 1
             WHERE show_id = :showId
               AND seat_id IN (:seatIds)
               AND (status = 'AVAILABLE'
                    OR (status = 'HELD' AND (held_until < :now OR booking_id = :bookingId)))
            """)
    int holdSeats(@Param("showId") UUID showId, @Param("seatIds") Collection<UUID> seatIds,
                  @Param("bookingId") UUID bookingId, @Param("heldUntil") Instant heldUntil,
                  @Param("now") Instant now);

    /** Frees seats, but only those still HELD by this booking (same idea as release_seats.lua). */
    @Modifying(clearAutomatically = true)
    @Query(nativeQuery = true, value = """
            UPDATE show_seat
               SET status = 'AVAILABLE', booking_id = NULL, held_until = NULL, version = version + 1
             WHERE show_id = :showId
               AND seat_id IN (:seatIds)
               AND status = 'HELD'
               AND booking_id = :bookingId
            """)
    int releaseSeats(@Param("showId") UUID showId, @Param("seatIds") Collection<UUID> seatIds,
                     @Param("bookingId") UUID bookingId);

    /**
     * Payment done: HELD by this booking → BOOKED, for good. A hold that has
     * technically run out but still belongs to this booking is accepted:
     * nobody else has taken the seat, so nobody is harmed by confirming it.
     */
    @Modifying(clearAutomatically = true)
    @Query(nativeQuery = true, value = """
            UPDATE show_seat
               SET status = 'BOOKED', held_until = NULL, version = version + 1
             WHERE show_id = :showId
               AND seat_id IN (:seatIds)
               AND status = 'HELD'
               AND booking_id = :bookingId
            """)
    int bookSeats(@Param("showId") UUID showId, @Param("seatIds") Collection<UUID> seatIds,
                  @Param("bookingId") UUID bookingId);

    @Query(nativeQuery = true, value = """
            SELECT count(*) FROM show_seat
             WHERE show_id = :showId AND seat_id IN (:seatIds) AND status = 'BOOKED' AND booking_id = :bookingId
            """)
    long countBookedBy(@Param("showId") UUID showId, @Param("seatIds") Collection<UUID> seatIds,
                       @Param("bookingId") UUID bookingId);

    /** Gives back everything this booking has among these seats, held OR booked (used when confirming fails). */
    @Modifying(clearAutomatically = true)
    @Query(nativeQuery = true, value = """
            UPDATE show_seat
               SET status = 'AVAILABLE', booking_id = NULL, held_until = NULL, version = version + 1
             WHERE show_id = :showId
               AND seat_id IN (:seatIds)
               AND booking_id = :bookingId
               AND status IN ('HELD', 'BOOKED')
            """)
    int releaseAllOf(@Param("showId") UUID showId, @Param("seatIds") Collection<UUID> seatIds,
                     @Param("bookingId") UUID bookingId);
}
