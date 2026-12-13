package dev.flashseat.booking.api.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import dev.flashseat.booking.domain.Booking;
import dev.flashseat.booking.domain.BookingStatus;

/**
 * What the API returns for a booking. A separate record instead of the JPA
 * entity: the API contract doesn't change when the table does, and internal
 * fields (version, paymentId, history) don't leak.
 *
 * @param holdExpiresAt pay before this (minus a safety margin); null until the seats are held
 */
public record BookingResponse(
        UUID id,
        UUID showId,
        BookingStatus status,
        List<Seat> seats,
        Long totalPaise,
        Instant holdExpiresAt,
        String failureReason,
        Instant createdAt,
        Instant updatedAt) {

    public record Seat(UUID seatId, Long pricePaise) {
    }

    public static BookingResponse from(Booking booking) {
        return new BookingResponse(booking.getId(), booking.getShowId(), booking.getStatus(),
                booking.getItems().stream().map(item -> new Seat(item.seatId(), item.pricePaise())).toList(),
                booking.getTotalPaise(), booking.getHoldExpiresAt(), booking.getFailureReason(),
                booking.getCreatedAt(), booking.getUpdatedAt());
    }
}
