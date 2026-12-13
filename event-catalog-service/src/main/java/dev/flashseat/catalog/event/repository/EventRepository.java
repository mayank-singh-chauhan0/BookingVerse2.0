package dev.flashseat.catalog.event.repository;

import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import dev.flashseat.catalog.event.domain.Event;
import dev.flashseat.catalog.event.domain.EventCategory;

public interface EventRepository extends JpaRepository<Event, UUID> {

    /**
     * Events filtered by category and/or city. A null filter means "any".
     *
     * <p>An event has no city itself; it's "in Mumbai" if at least one of its
     * shows is at a Mumbai venue, hence the EXISTS subquery. EXISTS (rather
     * than a JOIN) also means an event with 5 Mumbai shows appears once, not
     * 5 times. {@code cityLower} must already be lower-case.
     */
    @Query("""
            select e from Event e
            where (:category is null or e.category = :category)
              and (:cityLower is null or exists (
                    select 1 from Show s
                    where s.event = e and lower(s.venue.city) = :cityLower))
            """)
    Page<Event> search(@Param("category") EventCategory category,
                       @Param("cityLower") String cityLower,
                       Pageable pageable);
}
