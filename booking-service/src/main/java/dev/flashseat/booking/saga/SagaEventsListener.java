package dev.flashseat.booking.saga;

import java.util.UUID;
import java.util.function.Consumer;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import dev.flashseat.common.event.EventEnvelope;
import dev.flashseat.common.event.EventEnvelopes;
import dev.flashseat.common.event.SagaEvents.PaymentFailed;
import dev.flashseat.common.event.SagaEvents.PaymentRefunded;
import dev.flashseat.common.event.SagaEvents.PaymentSucceeded;
import dev.flashseat.common.event.SagaEvents.SeatsBookFailed;
import dev.flashseat.common.event.SagaEvents.SeatsBooked;
import dev.flashseat.common.event.SagaEvents.SeatsHeld;
import dev.flashseat.common.event.SagaEvents.SeatsHoldFailed;
import dev.flashseat.common.event.Topics;
import dev.flashseat.common.inbox.Inbox;
import tools.jackson.databind.json.JsonMapper;

/**
 * Kafka adapter for the replies from inventory and payment.
 *
 * <p>Each message is parsed and handed to {@link BookingSaga} through the
 * {@link Inbox}: a redelivered reply (same eventId) is skipped, and the
 * saga's changes commit together with the "processed" record.
 *
 * <p>If the saga throws (database down, or an optimistic-lock clash with a
 * customer's concurrent cancel), the transaction rolls back and the message
 * goes to the {@code <topic>-booking-service-retry} topic (common-lib's
 * KafkaRetryConfiguration); the retry 2 s later sees the NEW state. After 4
 * attempts it lands in {@code <topic>-booking-service-dlt}. A message that isn't even valid JSON skips the retries
 * and goes straight to the DLT: retrying can't fix it.
 */
@Component
public class SagaEventsListener {

    private final JsonMapper jsonMapper;
    private final Inbox inbox;
    private final BookingSaga saga;

    public SagaEventsListener(JsonMapper jsonMapper, Inbox inbox, BookingSaga saga) {
        this.jsonMapper = jsonMapper;
        this.inbox = inbox;
        this.saga = saga;
    }

    @KafkaListener(topics = Topics.SEATS_HELD)
    public void onSeatsHeld(String message) {
        handle(Topics.SEATS_HELD, message, SeatsHeld.class, saga::onSeatsHeld);
    }

    @KafkaListener(topics = Topics.SEATS_HOLD_FAILED)
    public void onSeatsHoldFailed(String message) {
        handle(Topics.SEATS_HOLD_FAILED, message, SeatsHoldFailed.class, saga::onSeatsHoldFailed);
    }

    @KafkaListener(topics = Topics.PAYMENT_SUCCEEDED)
    public void onPaymentSucceeded(String message) {
        handle(Topics.PAYMENT_SUCCEEDED, message, PaymentSucceeded.class, saga::onPaymentSucceeded);
    }

    @KafkaListener(topics = Topics.PAYMENT_FAILED)
    public void onPaymentFailed(String message) {
        handle(Topics.PAYMENT_FAILED, message, PaymentFailed.class, saga::onPaymentFailed);
    }

    @KafkaListener(topics = Topics.PAYMENT_REFUNDED)
    public void onPaymentRefunded(String message) {
        handle(Topics.PAYMENT_REFUNDED, message, PaymentRefunded.class, saga::onPaymentRefunded);
    }

    @KafkaListener(topics = Topics.SEATS_BOOKED)
    public void onSeatsBooked(String message) {
        handle(Topics.SEATS_BOOKED, message, SeatsBooked.class, saga::onSeatsBooked);
    }

    @KafkaListener(topics = Topics.SEATS_BOOK_FAILED)
    public void onSeatsBookFailed(String message) {
        handle(Topics.SEATS_BOOK_FAILED, message, SeatsBookFailed.class, saga::onSeatsBookFailed);
    }

    private <T> void handle(String topic, String message, Class<T> payloadType, Consumer<T> step) {
        EventEnvelope<T> envelope = EventEnvelopes.read(jsonMapper, message, payloadType);
        UUID eventId = envelope.eventId();
        inbox.processOnce(eventId, "booking." + topic, () -> step.accept(envelope.payload()));
    }
}
