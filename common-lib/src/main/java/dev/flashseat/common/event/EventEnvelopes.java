package dev.flashseat.common.event;

import tools.jackson.databind.JavaType;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads an incoming Kafka message into a typed {@code EventEnvelope<T>}.
 *
 * <p>Java erases generics at runtime: {@code EventEnvelope<SeatsHeld>.class}
 * doesn't exist. So we build the full generic type explicitly for Jackson,
 * otherwise the payload would come back as a plain Map.
 */
public final class EventEnvelopes {

    private EventEnvelopes() {
    }

    public static <T> EventEnvelope<T> read(JsonMapper jsonMapper, String json, Class<T> payloadType) {
        JavaType type = jsonMapper.getTypeFactory().constructParametricType(EventEnvelope.class, payloadType);
        return jsonMapper.readValue(json, type);
    }
}
