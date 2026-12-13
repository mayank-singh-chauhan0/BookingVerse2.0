package dev.flashseat.inventory.messaging;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import dev.flashseat.common.event.EventEnvelope;
import dev.flashseat.common.event.EventEnvelopes;
import dev.flashseat.common.event.SagaEvents.BookingConfirm;
import dev.flashseat.common.event.SagaEvents.BookingCreated;
import dev.flashseat.common.event.SagaEvents.SeatsRelease;
import dev.flashseat.common.event.Topics;
import dev.flashseat.common.inbox.Inbox;
import tools.jackson.databind.json.JsonMapper;

/**
 * Kafka adapter for booking-service's commands to inventory.
 *
 * <p>Each message: parse the envelope, then run the handler through the
 * {@link Inbox}, so a redelivered command (same eventId) is skipped instead of
 * being carried out twice. The consumer name is per topic: the same event id
 * could in theory be processed by several of our consumers, each exactly once.
 *
 * <p>If the handler throws (database down), the inbox transaction rolls back,
 * the listener throws, and the shared error handler retries the message.
 */
@Component
public class BookingEventsListener {

    private final JsonMapper jsonMapper;
    private final Inbox inbox;
    private final BookingCommandHandler handler;

    public BookingEventsListener(JsonMapper jsonMapper, Inbox inbox, BookingCommandHandler handler) {
        this.jsonMapper = jsonMapper;
        this.inbox = inbox;
        this.handler = handler;
    }

    @KafkaListener(topics = Topics.BOOKING_CREATED)
    public void onBookingCreated(String message) {
        EventEnvelope<BookingCreated> envelope = EventEnvelopes.read(jsonMapper, message, BookingCreated.class);
        inbox.processOnce(envelope.eventId(), "inventory." + Topics.BOOKING_CREATED,
                () -> handler.onBookingCreated(envelope.payload()));
    }

    @KafkaListener(topics = Topics.BOOKING_CONFIRM)
    public void onBookingConfirm(String message) {
        EventEnvelope<BookingConfirm> envelope = EventEnvelopes.read(jsonMapper, message, BookingConfirm.class);
        inbox.processOnce(envelope.eventId(), "inventory." + Topics.BOOKING_CONFIRM,
                () -> handler.onBookingConfirm(envelope.payload()));
    }

    @KafkaListener(topics = Topics.SEATS_RELEASE)
    public void onSeatsRelease(String message) {
        EventEnvelope<SeatsRelease> envelope = EventEnvelopes.read(jsonMapper, message, SeatsRelease.class);
        inbox.processOnce(envelope.eventId(), "inventory." + Topics.SEATS_RELEASE,
                () -> handler.onSeatsRelease(envelope.payload()));
    }
}
