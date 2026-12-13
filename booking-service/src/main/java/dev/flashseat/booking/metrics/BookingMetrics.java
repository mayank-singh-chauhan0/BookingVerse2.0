package dev.flashseat.booking.metrics;

import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import dev.flashseat.booking.domain.Booking;
import dev.flashseat.booking.domain.BookingStatus;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.persistence.PostPersist;
import jakarta.persistence.PostUpdate;

/**
 * The booking business metrics:
 * <ul>
 *   <li>{@code flashseat.booking.status{status}}: a counter per status a booking
 *       ENTERED. rate(...{status="CONFIRMED"}) is "bookings confirmed per second";
 *       CONFIRMED vs CANCELLED/EXPIRED/FAILED is the conversion funnel.</li>
 *   <li>{@code flashseat.saga.duration{outcome}}: time from "booking created" to
 *       the saga's outcome. With a histogram, so Grafana can show p95/p99.</li>
 * </ul>
 *
 * <p><b>Why a JPA entity listener?</b> Status changes happen in ten places
 * (the saga, the timeout sweeper, the REST service) and are saved by Hibernate's
 * dirty checking, not by an explicit save() call. Hibernate calls
 * {@link PostPersist}/{@link PostUpdate} after it has WRITTEN the booking row,
 * in all those places alike, so no caller can forget to count.
 *
 * <p><b>Why only after commit?</b> Written is not committed: the transaction
 * can still roll back (an optimistic-lock conflict, a failed outbox insert),
 * and then Kafka redelivers the message and the transition happens AGAIN.
 * Counting at commit time counts each real transition exactly once.
 *
 * <p>Spring Boot lets Hibernate get entity listeners from the Spring context,
 * which is why this can be a normal bean with constructor injection.
 */
@Component
public class BookingMetrics {

    /** Where the booking saga ends. REFUND_PENDING/REFUNDED are a later, separate flow. */
    private static final Set<BookingStatus> SAGA_OUTCOMES = EnumSet.of(
            BookingStatus.CONFIRMED, BookingStatus.FAILED, BookingStatus.CANCELLED, BookingStatus.EXPIRED);

    private final MeterRegistry meters;

    public BookingMetrics(MeterRegistry meters) {
        this.meters = meters;
        for (BookingStatus status : BookingStatus.values()) {
            statusCounter(status); // every series exists at 0 from the start
        }
    }

    @PostPersist
    @PostUpdate
    void bookingWritten(Booking booking) {
        List<BookingStatus> transitions = booking.takeUncountedTransitions();
        if (transitions.isEmpty()) {
            return;
        }
        // Read NOW, while the entity is in this state; the counting runs later
        Duration sagaTime = Duration.between(booking.getCreatedAt(), booking.getUpdatedAt());
        Runnable count = () -> transitions.forEach(status -> {
            statusCounter(status).increment();
            if (SAGA_OUTCOMES.contains(status)) {
                sagaTimer(status).record(sagaTime);
            }
        });

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    count.run();
                }
            });
        } else {
            count.run(); // no Spring transaction around us: the write is already final
        }
    }

    private Counter statusCounter(BookingStatus status) {
        return Counter.builder("flashseat.booking.status")
                .description("Bookings that entered each status")
                .tag("status", status.name())
                .register(meters);
    }

    private Timer sagaTimer(BookingStatus outcome) {
        return Timer.builder("flashseat.saga.duration")
                .description("Time from booking created to the saga's outcome")
                .tag("outcome", outcome.name())
                .register(meters);
    }
}
