package dev.flashseat.inventory.messaging;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import dev.flashseat.common.event.EventEnvelope;
import dev.flashseat.common.event.ShowCreated;
import dev.flashseat.common.event.Topics;
import dev.flashseat.inventory.seat.service.ShowSeatInitializer;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reacts to catalog's show.created: opens the show's seats for sale.
 *
 * <p>Kept thin on purpose: parse the message, hand off to a service. The
 * service method is what tests and future callers use; this class is just the
 * Kafka "adapter".
 *
 * <p>Offsets are committed only AFTER this method returns normally (Spring
 * Kafka's default). If we crash halfway, the message is delivered again on
 * restart, which is safe because ShowSeatInitializer is idempotent.
 */
@Component
public class ShowEventsListener {

    private static final Logger log = LoggerFactory.getLogger(ShowEventsListener.class);

    /**
     * Jackson needs the full generic type to build EventEnvelope&lt;ShowCreated&gt;
     * (Java erases generics at runtime). An anonymous TypeReference subclass keeps it.
     */
    private static final TypeReference<EventEnvelope<ShowCreated>> SHOW_CREATED_TYPE = new TypeReference<>() {
    };

    private final JsonMapper jsonMapper;
    private final ShowSeatInitializer showSeatInitializer;

    public ShowEventsListener(JsonMapper jsonMapper, ShowSeatInitializer showSeatInitializer) {
        this.jsonMapper = jsonMapper;
        this.showSeatInitializer = showSeatInitializer;
    }

    @KafkaListener(topics = Topics.SHOW_CREATED)
    public void onShowCreated(String message) {
        EventEnvelope<ShowCreated> envelope = jsonMapper.readValue(message, SHOW_CREATED_TYPE);
        log.info("Received {} (event {}) for show {}", envelope.eventType(), envelope.eventId(),
                envelope.aggregateId());
        showSeatInitializer.createSeats(envelope.payload());
    }
}
