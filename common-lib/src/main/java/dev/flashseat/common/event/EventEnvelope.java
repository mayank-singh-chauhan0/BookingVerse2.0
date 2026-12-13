package dev.flashseat.common.event;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

/**
 * The wrapper around every Kafka message in FlashSeat.
 *
 * <pre>
 * {
 *   "eventId": "8f2c...",          unique per message: consumers use it to skip duplicates
 *   "eventType": "show.created",   what happened
 *   "aggregateId": "5d1e...",      which entity it happened to (also the Kafka key)
 *   "occurredAt": "2026-12-09T14:22:01Z",
 *   "traceId": null,               filled in Stage 7 (OpenTelemetry)
 *   "version": 1,                  payload schema version, for evolving events safely
 *   "payload": { ... }             the event-specific record
 * }
 * </pre>
 *
 * <p>Why an envelope? The metadata (id, type, time, version) is the same for
 * every event, so consumers can log, deduplicate and route messages without
 * knowing the payload's shape.
 *
 * @param <T> the payload record type, e.g. {@link ShowCreated}
 */
public record EventEnvelope<T>(
        UUID eventId,
        String eventType,
        String aggregateId,
        Instant occurredAt,
        String traceId,
        int version,
        T payload) {

    public static final int CURRENT_VERSION = 1;

    /** Creates a new envelope with a fresh random eventId. */
    public static <T> EventEnvelope<T> of(String eventType, String aggregateId, T payload, Clock clock) {
        return new EventEnvelope<>(UUID.randomUUID(), eventType, aggregateId, clock.instant(),
                null, CURRENT_VERSION, payload);
    }
}
