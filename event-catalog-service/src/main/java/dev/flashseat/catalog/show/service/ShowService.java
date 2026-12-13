package dev.flashseat.catalog.show.service;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import dev.flashseat.catalog.event.domain.Event;
import dev.flashseat.catalog.event.service.EventService;
import dev.flashseat.catalog.show.api.dto.CreateShowRequest;
import dev.flashseat.catalog.show.api.dto.CreateShowRequest.PriceRequest;
import dev.flashseat.catalog.show.api.dto.ShowResponse;
import dev.flashseat.catalog.show.domain.Show;
import dev.flashseat.catalog.show.domain.ShowPrice;
import dev.flashseat.catalog.show.repository.ShowRepository;
import dev.flashseat.catalog.venue.domain.Section;
import dev.flashseat.catalog.venue.domain.Venue;
import dev.flashseat.catalog.venue.service.VenueService;
import dev.flashseat.common.error.BusinessRuleException;
import dev.flashseat.common.error.ForbiddenException;
import dev.flashseat.common.error.ResourceNotFoundException;
import dev.flashseat.common.event.ShowCreated;
import dev.flashseat.common.event.Topics;
import dev.flashseat.common.outbox.OutboxWriter;
import dev.flashseat.common.security.CurrentUser;

@Service
public class ShowService {

    /** Waiting-room speed for high-demand shows when the organizer doesn't choose one. */
    static final int DEFAULT_ADMIT_RATE_PER_SEC = 50;

    private final ShowRepository showRepository;
    private final EventService eventService;
    private final VenueService venueService;
    private final OutboxWriter outboxWriter;
    private final Clock clock;

    public ShowService(ShowRepository showRepository, EventService eventService, VenueService venueService,
                       OutboxWriter outboxWriter, Clock clock) {
        this.showRepository = showRepository;
        this.eventService = eventService;
        this.venueService = venueService;
        this.outboxWriter = outboxWriter;
        this.clock = clock;
    }

    /**
     * Creates a show and announces it (show.created) so inventory can open its seats.
     *
     * <p>The announcement is written to the OUTBOX table in this same
     * transaction: the show and its announcement are committed together, or
     * neither is. The outbox relay then delivers it to Kafka, retrying until
     * Kafka confirms. (Stage 2 sent it "after commit", which lost the event if
     * the service crashed or Kafka was down at that moment.)
     */
    @Transactional
    public ShowResponse create(UUID eventId, CreateShowRequest request, CurrentUser caller) {
        Event event = eventService.findEvent(eventId);
        if (!caller.admin() && !event.isOwnedBy(caller.userId())) {
            throw new ForbiddenException("not-event-owner", "Not your event",
                    "Only the event's organizer can add shows to it");
        }
        validateTimes(request);
        Venue venue = findVenueForShow(request.venueId());
        List<ShowPrice> prices = validatePrices(venue, request.prices());

        Integer admitRate = request.isHighDemand()
                ? (request.admitRatePerSec() != null ? request.admitRatePerSec() : DEFAULT_ADMIT_RATE_PER_SEC)
                : null;
        Show show = showRepository.save(new Show(event, venue, request.startsAt(), request.saleOpensAt(),
                request.saleClosesAt(), request.isHighDemand(), admitRate, prices, clock.instant()));

        outboxWriter.write(Topics.SHOW_CREATED, show.getId().toString(), toShowCreated(show));
        return ShowResponse.from(show);
    }

    private void validateTimes(CreateShowRequest request) {
        Instant now = clock.instant();
        if (!request.startsAt().isAfter(now)) {
            throw invalidTimes("The show must start in the future");
        }
        if (!request.saleOpensAt().isBefore(request.saleClosesAt())) {
            throw invalidTimes("Ticket sales must open before they close");
        }
        if (request.saleClosesAt().isAfter(request.startsAt())) {
            throw invalidTimes("Ticket sales must close before (or when) the show starts");
        }
    }

    /** A venue id in the BODY that doesn't exist is a bad request (422), not "this URL doesn't exist" (404). */
    private Venue findVenueForShow(UUID venueId) {
        try {
            return venueService.findVenue(venueId);
        } catch (ResourceNotFoundException e) {
            throw new BusinessRuleException("unknown-venue", "Unknown venue", "Venue " + venueId + " does not exist");
        }
    }

    /** Every section of the venue must have exactly one price, and no unknown sections may be priced. */
    private List<ShowPrice> validatePrices(Venue venue, List<PriceRequest> requested) {
        Set<UUID> venueSections = venue.getSections().stream().map(Section::getId).collect(Collectors.toSet());
        Map<UUID, Long> prices = new HashMap<>();
        for (PriceRequest price : requested) {
            if (!venueSections.contains(price.sectionId())) {
                throw invalidPrices("Section " + price.sectionId() + " is not part of venue " + venue.getId());
            }
            if (prices.put(price.sectionId(), price.pricePaise()) != null) {
                throw invalidPrices("Section " + price.sectionId() + " has more than one price");
            }
        }
        if (!prices.keySet().equals(venueSections)) {
            throw invalidPrices("Every section of the venue needs a price");
        }
        return prices.entrySet().stream().map(e -> new ShowPrice(e.getKey(), e.getValue())).toList();
    }

    /** Builds the self-contained Kafka payload: every seat with its section, position and price. */
    private ShowCreated toShowCreated(Show show) {
        List<ShowCreated.SeatInfo> seats = show.getVenue().getSections().stream()
                .flatMap(section -> {
                    long price = show.priceOf(section.getId()).orElseThrow();
                    return section.getSeats().stream().map(seat -> new ShowCreated.SeatInfo(
                            seat.getId(), section.getId(), section.getName(), seat.getRowLabel(),
                            seat.getSeatNumber(), seat.getX(), seat.getY(), price));
                })
                .toList();
        return new ShowCreated(show.getId(), show.getEvent().getId(), show.getVenue().getId(), show.getStartsAt(),
                show.getSaleOpensAt(), show.getSaleClosesAt(), show.isHighDemand(), seats);
    }

    private static BusinessRuleException invalidTimes(String detail) {
        return new BusinessRuleException("invalid-show-times", "Invalid show times", detail);
    }

    private static BusinessRuleException invalidPrices(String detail) {
        return new BusinessRuleException("invalid-prices", "Invalid prices", detail);
    }
}
