package dev.flashseat.catalog.show.api.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import dev.flashseat.catalog.show.domain.Show;
import dev.flashseat.catalog.show.domain.ShowStatus;
import dev.flashseat.catalog.venue.domain.Section;
import dev.flashseat.catalog.venue.domain.Venue;

/** A show as clients see it: when, where, and what each section costs. */
public record ShowResponse(UUID id, UUID eventId, VenueRef venue, Instant startsAt, Instant saleOpensAt,
                           Instant saleClosesAt, ShowStatus status, boolean highDemand, Integer admitRatePerSec,
                           List<PriceResponse> prices) {

    public record VenueRef(UUID id, String name, String city) {
    }

    public record PriceResponse(UUID sectionId, String sectionName, long pricePaise) {
    }

    /** Must be called inside a transaction: reads the venue's sections lazily. */
    public static ShowResponse from(Show show) {
        Venue venue = show.getVenue();
        // List prices in the venue's section order (front to back), with names
        List<PriceResponse> prices = venue.getSections().stream()
                .map(section -> price(show, section))
                .toList();
        return new ShowResponse(show.getId(), show.getEvent().getId(),
                new VenueRef(venue.getId(), venue.getName(), venue.getCity()),
                show.getStartsAt(), show.getSaleOpensAt(), show.getSaleClosesAt(), show.getStatus(),
                show.isHighDemand(), show.getAdmitRatePerSec(), prices);
    }

    private static PriceResponse price(Show show, Section section) {
        long paise = show.priceOf(section.getId())
                .orElseThrow(() -> new IllegalStateException("Show " + show.getId() + " has no price for section "
                        + section.getId()));
        return new PriceResponse(section.getId(), section.getName(), paise);
    }
}
