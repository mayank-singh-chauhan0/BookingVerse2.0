package dev.flashseat.inventory.seat.domain;

import java.io.Serializable;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;

/**
 * Composite primary key (show_id, seat_id): the same physical seat exists
 * once per show. A record gives us equals/hashCode for free, which JPA
 * needs for ids. JPA also requires id classes to be Serializable.
 */
@Embeddable
public record ShowSeatId(
        @Column(name = "show_id") UUID showId,
        @Column(name = "seat_id") UUID seatId) implements Serializable {
}
