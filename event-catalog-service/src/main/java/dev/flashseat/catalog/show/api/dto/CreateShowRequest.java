package dev.flashseat.catalog.show.api.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

/**
 * POST /api/events/{eventId}/shows body. Times are ISO-8601 instants
 * ("2026-12-24T15:30:00Z"). Every section of the venue needs exactly one price.
 *
 * <p><b>Why {@code Boolean}/{@code Long} and not {@code boolean}/{@code long}?</b>
 * Jackson 3 fails the whole request with a vague "Failed to read request" when a
 * field mapped to a primitive is missing ({@code FAIL_ON_NULL_FOR_PRIMITIVES} is
 * on by default since 3.0). With wrapper types a missing optional field is
 * simply null, and a missing required one gets a clear {@code @NotNull} error
 * that names the field.
 *
 * @param highDemand      optional, defaults to false
 * @param admitRatePerSec only for high-demand shows; defaults to 50 if omitted
 */
public record CreateShowRequest(
        @NotNull UUID venueId,
        @NotNull Instant startsAt,
        @NotNull Instant saleOpensAt,
        @NotNull Instant saleClosesAt,
        Boolean highDemand,
        @Min(1) @Max(10_000) Integer admitRatePerSec,
        @NotEmpty List<@Valid PriceRequest> prices) {

    public boolean isHighDemand() {
        return Boolean.TRUE.equals(highDemand);
    }

    public record PriceRequest(@NotNull UUID sectionId, @NotNull @Positive Long pricePaise) {
    }
}
