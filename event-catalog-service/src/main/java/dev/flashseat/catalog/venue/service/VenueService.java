package dev.flashseat.catalog.venue.service;

import java.time.Clock;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import dev.flashseat.catalog.venue.api.dto.CreateVenueRequest;
import dev.flashseat.catalog.venue.api.dto.CreateVenueRequest.SectionRequest;
import dev.flashseat.catalog.venue.api.dto.VenueResponse;
import dev.flashseat.catalog.venue.domain.Venue;
import dev.flashseat.catalog.venue.repository.VenueRepository;
import dev.flashseat.common.error.BusinessRuleException;
import dev.flashseat.common.error.ResourceNotFoundException;

/**
 * Venue use cases. Methods return DTOs, not entities, and do all their
 * database work inside the transaction (we turned Open Session in View off).
 */
@Service
public class VenueService {

    /**
     * Upper limit per venue. Every seat travels inside the show.created Kafka
     * message (about 200 bytes each); 2,000 seats stays well under Kafka's
     * 1 MB default message size.
     */
    static final int MAX_SEATS_PER_VENUE = 2_000;

    private final VenueRepository venueRepository;
    private final Clock clock;

    public VenueService(VenueRepository venueRepository, Clock clock) {
        this.venueRepository = venueRepository;
        this.clock = clock;
    }

    @Transactional
    public VenueResponse create(CreateVenueRequest request) {
        validateLayout(request.sections());

        Venue venue = new Venue(request.name(), request.city(), request.address(), clock.instant());
        for (SectionRequest section : request.sections()) {
            venue.addSection(section.name(), section.rowLabels(), section.seatsPerRow());
        }
        // cascade = ALL: saving the venue inserts its sections and all seats (batched, 50 per round trip)
        return VenueResponse.from(venueRepository.save(venue));
    }

    @Transactional(readOnly = true)
    public VenueResponse get(UUID venueId) {
        return VenueResponse.from(findVenue(venueId));
    }

    @Transactional(readOnly = true)
    public Page<VenueResponse> list(Pageable pageable) {
        return venueRepository.findAll(pageable).map(VenueResponse::from);
    }

    /** For other services in this app (ShowService). Must be called inside a transaction. */
    public Venue findVenue(UUID venueId) {
        return venueRepository.findById(venueId)
                .orElseThrow(() -> new ResourceNotFoundException("Venue", venueId));
    }

    /**
     * Rules that Bean Validation annotations can't express, because they
     * compare several fields: names and row labels must be unique across the
     * whole venue, and the total must stay under the limit.
     */
    private void validateLayout(List<SectionRequest> sections) {
        Set<String> sectionNames = new HashSet<>();
        Set<String> rowLabels = new HashSet<>();
        int totalSeats = 0;
        for (SectionRequest section : sections) {
            if (!sectionNames.add(section.name().trim().toLowerCase())) {
                throw invalidLayout("Section name '" + section.name() + "' is used twice");
            }
            for (String row : section.rowLabels()) {
                if (!rowLabels.add(row)) {
                    throw invalidLayout("Row '" + row + "' appears more than once in the venue");
                }
            }
            totalSeats += section.rowLabels().size() * section.seatsPerRow();
        }
        if (totalSeats > MAX_SEATS_PER_VENUE) {
            throw invalidLayout("A venue can have at most " + MAX_SEATS_PER_VENUE + " seats, this one has " + totalSeats);
        }
    }

    private static BusinessRuleException invalidLayout(String detail) {
        return new BusinessRuleException("invalid-venue-layout", "Invalid venue layout", detail);
    }
}
