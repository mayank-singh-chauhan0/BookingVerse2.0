package dev.flashseat.waitingroom.messaging;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import dev.flashseat.common.event.EventEnvelope;
import dev.flashseat.common.event.EventEnvelopes;
import dev.flashseat.common.event.ShowCreated;
import dev.flashseat.common.event.Topics;
import dev.flashseat.waitingroom.queue.WaitingRoomService;
import tools.jackson.databind.json.JsonMapper;

/**
 * show.created → open a waiting room if the show is high-demand.
 *
 * <p>No inbox table (there is no database): opening a queue is idempotent by
 * nature (same keys, same values, the rate is only set if absent), so a
 * redelivered message changes nothing.
 *
 * <p>This service has its OWN consumer group ({@code waiting-room-service}),
 * so it receives every show.created alongside inventory: Kafka delivers each
 * message once per group.
 */
@Component
public class ShowEventsListener {

    private final JsonMapper jsonMapper;
    private final WaitingRoomService waitingRoom;

    public ShowEventsListener(JsonMapper jsonMapper, WaitingRoomService waitingRoom) {
        this.jsonMapper = jsonMapper;
        this.waitingRoom = waitingRoom;
    }

    @KafkaListener(topics = Topics.SHOW_CREATED)
    public void onShowCreated(String message) {
        EventEnvelope<ShowCreated> envelope = EventEnvelopes.read(jsonMapper, message, ShowCreated.class);
        ShowCreated show = envelope.payload();
        if (show.highDemand()) {
            waitingRoom.openQueue(show.showId(), show.saleOpensAt(), show.saleClosesAt());
        }
    }
}
