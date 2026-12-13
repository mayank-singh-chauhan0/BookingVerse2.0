package dev.flashseat.catalog.event.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import dev.flashseat.catalog.event.domain.EventCategory;

/** POST /api/events body. The organizer is taken from the token, never from the body. */
public record CreateEventRequest(
        @NotBlank @Size(max = 200) String title,
        @Size(max = 5000) String description,
        @NotNull EventCategory category,
        @Size(max = 500) String posterUrl) {
}
