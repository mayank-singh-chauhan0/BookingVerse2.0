package dev.flashseat.common.outbox;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;

/**
 * Copies committed outbox rows to Kafka (the "polling publisher").
 *
 * <pre>
 * every 50 ms, on ONE instance (ShedLock), until the outbox is empty:
 *   BEGIN
 *     SELECT ... FROM outbox_event WHERE published_at IS NULL
 *       ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED
 *     send each row to Kafka, wait for the broker's acknowledgement
 *     UPDATE outbox_event SET published_at = now() WHERE id IN (the acknowledged ones)
 *   COMMIT
 * </pre>
 *
 * <p><b>At-least-once:</b> if we crash after Kafka acknowledged a message but
 * before the UPDATE commits, that row is sent again on the next run.
 * Duplicates are possible; LOSS is not. Every consumer is therefore idempotent
 * (inbox table, or naturally idempotent SQL).
 *
 * <p><b>Order:</b> rows are sent in insertion order (BIGSERIAL id). If one
 * send fails, we stop there and retry from that row next time, so later events
 * of the same booking never overtake an earlier one. ShedLock keeps a single
 * relay running at a time across all instances of the service, which is what
 * keeps that order. {@code SKIP LOCKED} is the second safety net: if a relay
 * ever overran its lock (a very long GC pause) and a second relay started,
 * the two would pick DIFFERENT rows instead of sending the same ones twice.
 *
 * <p><b>Speed</b> (Stage 8): every step of the saga crosses an outbox, so the
 * poll interval is paid 2 times before a customer's seats are held and 4 more
 * before the booking is confirmed. And one batch per poll was a ceiling: 100 rows per
 * 200 ms. Now a full batch is followed by the next one immediately.
 */
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private static final String SELECT_BATCH = """
            SELECT id, topic, message_key, payload::text AS payload, created_at, trace_parent
              FROM outbox_event
             WHERE published_at IS NULL
             ORDER BY id
             LIMIT ?
               FOR UPDATE SKIP LOCKED
            """;

    /**
     * Stop draining after this long and let the next run continue. Must stay well
     * below the lock's 30 s: past that, another instance may start a relay too.
     */
    private static final Duration MAX_RUN = Duration.ofSeconds(10);

    /** How long to wait for Kafka to acknowledge a whole batch. */
    private static final Duration SEND_TIMEOUT = Duration.ofSeconds(10);

    private record OutboxRow(long id, String topic, String key, String payload, Instant createdAt,
                             String traceParent) {
    }

    private final JdbcTemplate jdbcTemplate;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final int batchSize;
    private final Duration retention;
    private final OutboxTracing tracing;

    public OutboxRelay(JdbcTemplate jdbcTemplate, KafkaTemplate<String, String> kafkaTemplate,
                       TransactionTemplate transactionTemplate, Clock clock, int batchSize, Duration retention,
                       OutboxTracing tracing) {
        this.jdbcTemplate = jdbcTemplate;
        this.kafkaTemplate = kafkaTemplate;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
        this.batchSize = batchSize;
        this.retention = retention;
        this.tracing = tracing;
    }

    @Scheduled(fixedDelayString = "${flashseat.outbox.poll-interval-ms:50}")
    @SchedulerLock(name = "outbox-relay", lockAtMostFor = "PT30S")
    public void relay() {
        Instant stopAt = clock.instant().plus(MAX_RUN);
        Integer sent;
        do {
            // One transaction per batch: locks are short, and a crash repeats at most one batch
            sent = transactionTemplate.execute(tx -> relayBatch());
            if (sent != null && sent > 0) {
                log.debug("Outbox relay published {} event(s)", sent);
            }
            // A full batch means there is probably more. Less than that: the outbox is
            // empty, or Kafka refused a row (then wait for the next run, don't spin).
        } while (sent != null && sent == batchSize && clock.instant().isBefore(stopAt));
    }

    /** Must run inside a transaction: the row locks from FOR UPDATE live until COMMIT. */
    int relayBatch() {
        List<OutboxRow> rows = jdbcTemplate.query(SELECT_BATCH,
                (rs, i) -> new OutboxRow(rs.getLong("id"), rs.getString("topic"), rs.getString("message_key"),
                        rs.getString("payload"), rs.getTimestamp("created_at").toInstant(),
                        rs.getString("trace_parent")),
                batchSize);
        if (rows.isEmpty()) {
            return 0;
        }

        // Send all at once (fast), then collect acknowledgements IN ORDER.
        // The idempotent Kafka producer keeps per-partition order for in-flight sends.
        // Each send continues the trace of the request that wrote the row (OutboxTracing).
        Instant now = clock.instant();
        List<CompletableFuture<SendResult<String, String>>> sends = new ArrayList<>();
        for (OutboxRow row : rows) {
            sends.add(tracing.send(row.traceParent(), row.topic(), Duration.between(row.createdAt(), now),
                    () -> kafkaTemplate.send(row.topic(), row.key(), row.payload())));
        }

        List<Long> published = new ArrayList<>();
        Instant deadline = clock.instant().plus(SEND_TIMEOUT);
        for (int i = 0; i < rows.size(); i++) {
            try {
                long waitMs = Math.max(0, Duration.between(clock.instant(), deadline).toMillis());
                sends.get(i).get(waitMs, TimeUnit.MILLISECONDS);
                published.add(rows.get(i).id());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (ExecutionException | TimeoutException e) {
                // Stop at the first failure, to keep order. Retried on the next run.
                log.warn("Kafka did not accept outbox event {} for topic {} (will retry): {}", rows.get(i).id(),
                        rows.get(i).topic(), e.getMessage());
                break;
            }
        }

        if (!published.isEmpty()) {
            jdbcTemplate.update("UPDATE outbox_event SET published_at = ? WHERE id = ANY(?)", ps -> {
                ps.setTimestamp(1, Timestamp.from(clock.instant()));
                ps.setArray(2, ps.getConnection().createArrayOf("bigint", published.toArray()));
            });
        }
        return published.size();
    }

    /**
     * Published rows are only kept for debugging ("what did we send?"), so
     * delete them after a while. Otherwise the table grows forever and the
     * relay's query gets slower.
     */
    @Scheduled(fixedDelayString = "${flashseat.outbox.cleanup-interval-ms:3600000}", initialDelay = 60_000)
    @SchedulerLock(name = "outbox-cleanup", lockAtMostFor = "PT5M")
    public void deletePublishedEvents() {
        int deleted = jdbcTemplate.update("DELETE FROM outbox_event WHERE published_at < ?",
                Timestamp.from(clock.instant().minus(retention)));
        if (deleted > 0) {
            log.info("Deleted {} published outbox event(s) older than {}", deleted, retention);
        }
    }
}
