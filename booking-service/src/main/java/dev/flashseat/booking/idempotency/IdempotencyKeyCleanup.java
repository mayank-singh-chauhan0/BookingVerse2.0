package dev.flashseat.booking.idempotency;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;

/**
 * Forgets Idempotency-Keys after {@code retention} (24 h by default, like
 * Stripe). Clients retry within seconds or minutes; keeping keys forever
 * would only grow the table. A retry with a forgotten key runs as a new
 * request, which for our endpoints is still safe: a second "create" makes a
 * new booking, and a second "pay" is refused because the booking is no
 * longer SEATS_HELD.
 *
 * <p>ShedLock: with several booking-service replicas, only one deletes.
 */
@Component
public class IdempotencyKeyCleanup {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyKeyCleanup.class);

    private final JdbcClient jdbc;
    private final Clock clock;
    private final Duration retention;

    public IdempotencyKeyCleanup(JdbcClient jdbc, Clock clock,
                                 @Value("${flashseat.booking.idempotency-key-retention:24h}") Duration retention) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.retention = retention;
    }

    @Scheduled(fixedDelayString = "${flashseat.booking.idempotency-cleanup-interval-ms:3600000}")
    @SchedulerLock(name = "idempotency-key-cleanup")
    public void deleteExpiredKeys() {
        int deleted = jdbc.sql("DELETE FROM idempotency_key WHERE created_at < :cutoff")
                .param("cutoff", Timestamp.from(clock.instant().minus(retention)))
                .update();
        if (deleted > 0) {
            log.info("Deleted {} expired idempotency key(s)", deleted);
        }
    }
}
