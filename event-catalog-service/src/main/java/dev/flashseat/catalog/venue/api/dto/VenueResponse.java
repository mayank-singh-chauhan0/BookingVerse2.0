package dev.flashseat.catalog.venue.api.dto;

import java.util.List;
import java.util.UUID;

import dev.flashseat.catalog.venue.domain.Section;
import dev.flashseat.catalog.venue.domain.Venue;

/**
 * What the API returns for a venue. A separate record (a DTO) instead of the
 * JPA entity itself, so that:
 * <ul>
 *   <li>the API shape doesn't change when the table does</li>
 *   <li>JSON serialization never triggers lazy loading, or loops forever on
 *       venue → section → venue</li>
 * </ul>
 * Mapping is plain Java, written by hand: a few lines, nothing hidden.
 */
public record VenueResponse(UUID id, String name, String city, String address, int totalSeats,
                            List<SectionResponse> sections) {

    public record SectionResponse(UUID id, String name, List<String> rowLabels, int seatsPerRow, int seatCount) {
    }

    public static VenueResponse from(Venue venue) {
        List<SectionResponse> sections = venue.getSections().stream()
                .map(VenueResponse::section)
                .toList();
        return new VenueResponse(venue.getId(), venue.getName(), venue.getCity(), venue.getAddress(),
                venue.totalSeats(), sections);
    }

    private static SectionResponse section(Section section) {
        return new SectionResponse(section.getId(), section.getName(), section.rowLabels(),
                section.seatsPerRow(), section.getSeats().size());
    }
}
