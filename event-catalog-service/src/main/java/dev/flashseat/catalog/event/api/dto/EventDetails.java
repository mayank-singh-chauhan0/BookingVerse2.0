package dev.flashseat.catalog.event.api.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import dev.flashseat.catalog.event.domain.Event;
import dev.flashseat.catalog.event.domain.EventCategory;
import dev.flashseat.catalog.show.api.dto.ShowResponse;

/** GET /api/events/{id}: the event plus all its shows (dates, venues, prices). */
public record EventDetails(UUID id, String title, String description, EventCategory category, String posterUrl,
                           Instant createdAt, List<ShowResponse> shows) {

    public static EventDetails from(Event event, List<ShowResponse> shows) {
        return new EventDetails(event.getId(), event.getTitle(), event.getDescription(), event.getCategory(),
                event.getPosterUrl(), event.getCreatedAt(), shows);
    }
}
