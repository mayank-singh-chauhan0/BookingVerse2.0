package dev.flashseat.common.outbox;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import dev.flashseat.common.event.EventEnvelope;
import tools.jackson.databind.json.JsonMapper;

/**
 * Writes an event to the {@code outbox_event} table, in the CALLER's transaction.
 *
 * <p><b>The problem it solves ("dual write"):</b> a service must change its
 * database AND tell Kafka. Two separate systems can't be updated atomically:
 * crash between the two and one happened without the other. Instead, we write
 * the event as a ROW, in the same database transaction as the business change.
 * Either both are committed or neither is. {@link OutboxRelay} later copies
 * committed rows to Kafka.
 *
 * <p>{@code Propagation.MANDATORY}: calling this without an open transaction
 * throws immediately. Writing an outbox row in its own little transaction
 * would silently bring back the exact problem the outbox exists to solve.
 */
public class OutboxWriter {

    private static final String INSERT = """
            INSERT INTO outbox_event (event_id, topic, message_key, event_type, payload, created_at, trace_parent)
            VALUES (?, ?, ?, ?, ?::jsonb, ?, ?)
            """;

    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final OutboxTracing tracing;

    public OutboxWriter(JdbcTemplate jdbcTemplate, JsonMapper jsonMapper, Clock clock, OutboxTracing tracing) {
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
        this.tracing = tracing;
    }

    /**
     * @param topic   Kafka topic (also used as the event type: one topic per event type)
     * @param key     Kafka message key: decides the partition, so events with the same key stay in order
     * @param payload one of the records in {@code SagaEvents} (or {@code ShowCreated})
     * @return the new event's id
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID write(String topic, String key, Object payload) {
        EventEnvelope<Object> envelope = EventEnvelope.of(topic, key, payload, clock);
        // trace_parent: the trace this event belongs to, so the relay can continue it (see OutboxTracing)
        jdbcTemplate.update(INSERT, envelope.eventId(), topic, key, topic,
                jsonMapper.writeValueAsString(envelope), Timestamp.from(envelope.occurredAt()),
                tracing.currentTraceParent());
        return envelope.eventId();
    }
}
