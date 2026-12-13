package dev.flashseat.catalog.show.repository;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;

import dev.flashseat.catalog.show.domain.Show;

public interface ShowRepository extends JpaRepository<Show, UUID> {

    /**
     * {@code @EntityGraph} loads each show's venue in the SAME query (a join),
     * instead of one extra query per show when we read show.getVenue() later:
     * the classic "N+1 queries" problem.
     */
    @EntityGraph(attributePaths = "venue")
    List<Show> findByEventIdOrderByStartsAt(UUID eventId);
}
