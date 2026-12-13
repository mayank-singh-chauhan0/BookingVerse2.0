package dev.flashseat.catalog.event.domain;

/** Stored as text (@Enumerated(STRING)), so reordering these constants can't corrupt data. */
public enum EventCategory {
    MOVIE, CONCERT, COMEDY, SPORTS, THEATRE
}
