package dev.flashseat.catalog.venue.api;

import java.net.URI;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import dev.flashseat.catalog.common.PageResponse;
import dev.flashseat.catalog.venue.api.dto.CreateVenueRequest;
import dev.flashseat.catalog.venue.api.dto.VenueResponse;
import dev.flashseat.catalog.venue.service.VenueService;

/**
 * Venues. Creating one is ADMIN-only (see SecurityConfig); reading is public.
 * Controllers stay thin: translate HTTP to a service call and back, nothing more.
 */
@RestController
@RequestMapping("/api/venues")
public class VenueController {

    private final VenueService venueService;

    public VenueController(VenueService venueService) {
        this.venueService = venueService;
    }

    /** 201 Created + a Location header pointing at the new venue (REST convention). */
    @PostMapping
    public ResponseEntity<VenueResponse> create(@Valid @RequestBody CreateVenueRequest request) {
        VenueResponse venue = venueService.create(request);
        return ResponseEntity.created(URI.create("/api/venues/" + venue.id())).body(venue);
    }

    @GetMapping("/{venueId}")
    public VenueResponse get(@PathVariable UUID venueId) {
        return venueService.get(venueId);
    }

    @GetMapping
    public PageResponse<VenueResponse> list(@RequestParam(defaultValue = "0") @Min(0) int page,
                                            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return PageResponse.of(venueService.list(PageRequest.of(page, size, Sort.by("name"))), v -> v);
    }
}
