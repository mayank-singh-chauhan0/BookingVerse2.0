package dev.flashseat.catalog.event.service;

import java.time.Clock;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import dev.flashseat.catalog.event.api.dto.CreateEventRequest;
import dev.flashseat.catalog.event.api.dto.EventDetails;
import dev.flashseat.catalog.event.api.dto.EventSummary;
import dev.flashseat.catalog.event.domain.Event;
import dev.flashseat.catalog.event.domain.EventCategory;
import dev.flashseat.catalog.event.repository.EventRepository;
import dev.flashseat.catalog.show.api.dto.ShowResponse;
import dev.flashseat.catalog.show.repository.ShowRepository;
import dev.flashseat.common.error.ResourceNotFoundException;
import dev.flashseat.common.security.CurrentUser;

@Service
public class EventService {

    private final EventRepository eventRepository;
    private final ShowRepository showRepository;
    private final Clock clock;

    public EventService(EventRepository eventRepository, ShowRepository showRepository, Clock clock) {
        this.eventRepository = eventRepository;
        this.showRepository = showRepository;
        this.clock = clock;
    }

    /** The caller becomes the event's owner. */
    @Transactional
    public EventDetails create(CreateEventRequest request, CurrentUser organizer) {
        Event event = eventRepository.save(new Event(request.title(), request.description(), request.category(),
                organizer.userId(), request.posterUrl(), clock.instant()));
        return EventDetails.from(event, List.of());
    }

    @Transactional(readOnly = true)
    public Page<EventSummary> search(EventCategory category, String city, Pageable pageable) {
        String cityLower = (city == null || city.isBlank()) ? null : city.trim().toLowerCase(Locale.ROOT);
        return eventRepository.search(category, cityLower, pageable).map(EventSummary::from);
    }

    @Transactional(readOnly = true)
    public EventDetails get(UUID eventId) {
        Event event = findEvent(eventId);
        List<ShowResponse> shows = showRepository.findByEventIdOrderByStartsAt(eventId).stream()
                .map(ShowResponse::from)
                .toList();
        return EventDetails.from(event, shows);
    }

    /** For ShowService. Must be called inside a transaction. */
    public Event findEvent(UUID eventId) {
        return eventRepository.findById(eventId)
                .orElseThrow(() -> new ResourceNotFoundException("Event", eventId));
    }
}
