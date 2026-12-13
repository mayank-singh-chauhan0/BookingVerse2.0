package dev.flashseat.booking.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;

/**
 * One seat of a booking. An {@code @Embeddable} value, not an entity: it has
 * no life of its own outside its booking (stored in table booking_item).
 *
 * @param pricePaise null until inventory replies with seats.held. The price
 *                   ALWAYS comes from inventory, never from the client's request.
 */
@Embeddable
public record BookingItem(
        @Column(name = "seat_id", nullable = false) UUID seatId,
        @Column(name = "price_paise") Long pricePaise) {
}
