package dev.flashseat.booking.repository;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.data.domain.Limit;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import dev.flashseat.booking.domain.Booking;

public interface BookingRepository extends JpaRepository<Booking, UUID> {

    Page<Booking> findByUserIdOrderByCreatedAtDesc(String userId, Pageable pageable);

    /**
     * Bookings the saga has to give up on:
     * <ul>
     *   <li>seats held (or payment started) but the hold's deadline has passed</li>
     *   <li>still PENDING long after creation: inventory never answered</li>
     * </ul>
     * Only ids: each booking is then expired in its own small transaction.
     * Both conditions are served by the partial indexes in V1__create_booking.sql.
     */
    @Query("""
            SELECT b.id FROM Booking b
             WHERE (b.status IN (dev.flashseat.booking.domain.BookingStatus.SEATS_HELD,
                                 dev.flashseat.booking.domain.BookingStatus.PAYMENT_PENDING)
                    AND b.holdExpiresAt < :now)
                OR (b.status = dev.flashseat.booking.domain.BookingStatus.PENDING
                    AND b.createdAt < :pendingCutoff)
            """)
    List<UUID> findTimedOut(@Param("now") Instant now, @Param("pendingCutoff") Instant pendingCutoff, Limit limit);
}
