package dev.flashseat.payment.repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import dev.flashseat.payment.domain.Refund;

public interface RefundRepository extends JpaRepository<Refund, UUID> {

    Optional<Refund> findByPaymentId(UUID paymentId);

    @Query("""
            SELECT r.id FROM Refund r
             WHERE r.status = dev.flashseat.payment.domain.Refund.Status.PENDING AND r.nextAttemptAt <= :now
             ORDER BY r.nextAttemptAt
            """)
    List<UUID> findDue(@Param("now") Instant now, Limit limit);
}
