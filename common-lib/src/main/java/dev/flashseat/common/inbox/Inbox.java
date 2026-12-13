package dev.flashseat.common.inbox;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Makes a Kafka consumer idempotent: each event is processed at most once per consumer.
 *
 * <p>Kafka (and our outbox relay) deliver at-least-once, so the same event can
 * arrive twice. Running "charge the customer" or "hold the seats" twice would
 * be a bug. So, in ONE database transaction:
 * <pre>
 *   INSERT INTO processed_event (event_id, consumer) ... ON CONFLICT DO NOTHING
 *     1 row inserted → first time: run the business logic (and its outbox writes)
 *     0 rows         → seen before: skip
 *   COMMIT
 * </pre>
 * The record "I processed event X" and the EFFECTS of processing X are
 * committed together or not at all. If we crash halfway, both roll back and
 * the redelivered event is processed normally.
 *
 * <p>Two copies arriving at the same moment (e.g. during a consumer rebalance)
 * are safe too: the second INSERT waits on the first one's row lock, then
 * finds the conflict and inserts nothing.
 */
public class Inbox {

    private static final Logger log = LoggerFactory.getLogger(Inbox.class);

    private static final String INSERT = """
            INSERT INTO processed_event (event_id, consumer, processed_at)
            VALUES (?, ?, ?)
            ON CONFLICT (event_id, consumer) DO NOTHING
            """;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    public Inbox(JdbcTemplate jdbcTemplate, TransactionTemplate transactionTemplate, Clock clock) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
    }

    /**
     * Runs {@code work} in a new transaction, unless this consumer already
     * processed {@code eventId}.
     *
     * @param consumer identifies the consumer, e.g. "inventory.booking-created". The same event
     *                 may legitimately be processed once by EACH of several consumers.
     * @return true if the work ran, false if the event was a duplicate
     */
    public boolean processOnce(UUID eventId, String consumer, Runnable work) {
        Boolean processed = transactionTemplate.execute(tx -> {
            int inserted = jdbcTemplate.update(INSERT, eventId, consumer, Timestamp.from(clock.instant()));
            if (inserted == 0) {
                log.info("Skipping duplicate event {} for consumer {}", eventId, consumer);
                return false;
            }
            work.run();
            return true;
        });
        return Boolean.TRUE.equals(processed);
    }
}
