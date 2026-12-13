package dev.flashseat.catalog.event.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * Something people buy tickets for: a movie, a concert. It has no date or
 * place itself; those belong to its {@code Show}s.
 */
@Entity
@Table(name = "event")
public class Event {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false)
    private String title;

    private String description;

    // STRING, not ORDINAL: ORDINAL stores 0,1,2... and silently changes meaning
    // if someone inserts a new constant in the middle of the enum.
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private EventCategory category;

    /** Keycloak user id ("sub") of the organizer who owns this event. */
    @Column(name = "organizer_id", nullable = false)
    private String organizerId;

    @Column(name = "poster_url")
    private String posterUrl;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected Event() {
    }

    public Event(String title, String description, EventCategory category, String organizerId,
                 String posterUrl, Instant createdAt) {
        this.title = title;
        this.description = description;
        this.category = category;
        this.organizerId = organizerId;
        this.posterUrl = posterUrl;
        this.createdAt = createdAt;
    }

    public boolean isOwnedBy(String userId) {
        return organizerId.equals(userId);
    }

    public UUID getId() {
        return id;
    }

    public String getTitle() {
        return title;
    }

    public String getDescription() {
        return description;
    }

    public EventCategory getCategory() {
        return category;
    }

    public String getOrganizerId() {
        return organizerId;
    }

    public String getPosterUrl() {
        return posterUrl;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
