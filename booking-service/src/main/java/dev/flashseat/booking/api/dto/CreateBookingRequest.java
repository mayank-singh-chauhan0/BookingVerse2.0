package dev.flashseat.booking.api.dto;

import java.util.List;
import java.util.UUID;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;

/**
 * Body of POST /api/bookings. Only WHICH seats: never a price. Prices come
 * from inventory, so a client can't book a ₹750 recliner for ₹1.
 *
 * <p>The max-seats limit is checked in BookingService (it's configurable, and
 * annotation values must be compile-time constants).
 */
public record CreateBookingRequest(
        @NotNull UUID showId,
        @NotEmpty List<@NotNull UUID> seatIds) {
}
