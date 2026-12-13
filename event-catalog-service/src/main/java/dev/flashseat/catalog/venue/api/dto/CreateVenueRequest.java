package dev.flashseat.catalog.venue.api.dto;

import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * POST /api/venues body. A cinema hall is described compactly as sections of
 * equal-length rows; the service generates the individual seats.
 *
 * <pre>
 * { "name": "Screen 1", "city": "Mumbai", "address": "...",
 *   "sections": [ { "name": "Silver", "rowLabels": ["A","B"], "seatsPerRow": 20 },
 *                 { "name": "Gold",   "rowLabels": ["C"],     "seatsPerRow": 18 } ] }
 * </pre>
 *
 * The annotations are checked by {@code @Valid} in the controller, before any
 * of our code runs. Limits keep one request from creating millions of rows.
 */
public record CreateVenueRequest(
        @NotBlank @Size(max = 200) String name,
        @NotBlank @Size(max = 100) String city,
        @Size(max = 500) String address,
        @NotEmpty @Size(max = 10) List<@Valid SectionRequest> sections) {

    public record SectionRequest(
            @NotBlank @Size(max = 100) String name,
            @NotEmpty @Size(max = 30)
            List<@NotBlank @Pattern(regexp = "[A-Z]{1,3}", message = "must be 1-3 capital letters") String> rowLabels,
            // Integer, not int: see CreateShowRequest for why (Jackson 3 + missing primitives)
            @NotNull @Min(1) @Max(50) Integer seatsPerRow) {
    }
}
