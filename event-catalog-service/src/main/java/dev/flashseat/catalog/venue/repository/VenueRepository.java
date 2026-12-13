package dev.flashseat.catalog.venue.repository;

import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import dev.flashseat.catalog.venue.domain.Venue;

/**
 * Spring Data generates the implementation at startup: save, findById,
 * findAll(Pageable), ... come for free.
 */
public interface VenueRepository extends JpaRepository<Venue, UUID> {
}
