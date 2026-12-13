package dev.flashseat.catalog.event.api;

import java.net.URI;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import dev.flashseat.catalog.common.PageResponse;
import dev.flashseat.catalog.event.api.dto.CreateEventRequest;
import dev.flashseat.catalog.event.api.dto.EventDetails;
import dev.flashseat.catalog.event.api.dto.EventSummary;
import dev.flashseat.catalog.event.domain.EventCategory;
import dev.flashseat.catalog.event.service.EventService;
import dev.flashseat.common.security.CurrentUser;

@RestController
@RequestMapping("/api/events")
public class EventController {

    private final EventService eventService;

    public EventController(EventService eventService) {
        this.eventService = eventService;
    }

    /**
     * Spring injects the {@link JwtAuthenticationToken} of the logged-in caller.
     * SecurityConfig already guaranteed the ORGANIZER (or ADMIN) role.
     */
    @PostMapping
    public ResponseEntity<EventDetails> create(@Valid @RequestBody CreateEventRequest request,
                                               JwtAuthenticationToken authentication) {
        EventDetails event = eventService.create(request, CurrentUser.from(authentication));
        return ResponseEntity.created(URI.create("/api/events/" + event.id())).body(event);
    }

    /** GET /api/events?city=Mumbai&amp;category=MOVIE&amp;page=0&amp;size=20, newest first. */
    @GetMapping
    public PageResponse<EventSummary> search(@RequestParam(required = false) String city,
                                             @RequestParam(required = false) EventCategory category,
                                             @RequestParam(defaultValue = "0") @Min(0) int page,
                                             @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        var pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        return PageResponse.of(eventService.search(category, city, pageable), e -> e);
    }

    @GetMapping("/{eventId}")
    public EventDetails get(@PathVariable UUID eventId) {
        return eventService.get(eventId);
    }
}
