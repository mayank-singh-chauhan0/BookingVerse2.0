package dev.flashseat.payment.repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import dev.flashseat.payment.domain.Payment;

public interface PaymentRepository extends JpaRepository<Payment, UUID> {

    Optional<Payment> findByBookingId(UUID bookingId);

    boolean existsByBookingId(UUID bookingId);

    /** PENDING payments whose next look is due (served by the partial index idx_payment_due). */
    @Query("""
            SELECT p.id FROM Payment p
             WHERE p.status = dev.flashseat.payment.domain.PaymentStatus.PENDING AND p.nextAttemptAt <= :now
             ORDER BY p.nextAttemptAt
            """)
    List<UUID> findDue(@Param("now") Instant now, Limit limit);
}
