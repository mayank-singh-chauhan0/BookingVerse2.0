package dev.flashseat.catalog.event.api.dto;

import java.time.Instant;
import java.util.UUID;

import dev.flashseat.catalog.event.domain.Event;
import dev.flashseat.catalog.event.domain.EventCategory;

/** One row of the event list. Deliberately small: lists can be long. */
public record EventSummary(UUID id, String title, EventCategory category, String posterUrl, Instant createdAt) {

    public static EventSummary from(Event event) {
        return new EventSummary(event.getId(), event.getTitle(), event.getCategory(), event.getPosterUrl(),
                event.getCreatedAt());
    }
}
