package dev.flashseat.catalog.show.api;

import java.net.URI;
import java.util.UUID;

import jakarta.validation.Valid;

import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import dev.flashseat.catalog.show.api.dto.CreateShowRequest;
import dev.flashseat.catalog.show.api.dto.ShowResponse;
import dev.flashseat.catalog.show.service.ShowService;
import dev.flashseat.common.security.CurrentUser;

/**
 * Shows are created under their event (/api/events/{id}/shows) so the URL
 * itself says which event they belong to. Reading them is part of
 * GET /api/events/{id}; the live seat map is inventory's /api/shows/{id}/seats.
 */
@RestController
@RequestMapping("/api/events/{eventId}/shows")
public class ShowController {

    private final ShowService showService;

    public ShowController(ShowService showService) {
        this.showService = showService;
    }

    @PostMapping
    public ResponseEntity<ShowResponse> create(@PathVariable UUID eventId,
                                               @Valid @RequestBody CreateShowRequest request,
                                               JwtAuthenticationToken authentication) {
        ShowResponse show = showService.create(eventId, request, CurrentUser.from(authentication));
        // The seat map for this show lives in inventory-service
        return ResponseEntity.created(URI.create("/api/shows/" + show.id() + "/seats")).body(show);
    }
}
