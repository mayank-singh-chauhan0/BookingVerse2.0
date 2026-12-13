package dev.flashseat.inventory.seat.api.dto;

import java.util.List;
import java.util.UUID;

import dev.flashseat.inventory.seat.domain.SeatStatus;

/**
 * GET /api/shows/{showId}/seats. Everything the frontend needs to draw the
 * seat map and colour each seat, in one response.
 *
 * <p>No booking ids or hold times are exposed: other customers don't need to
 * know WHO holds a seat or for how long.
 */
public record SeatMapResponse(UUID showId, long available, long held, long booked, List<SeatView> seats) {

    public record SeatView(UUID seatId, UUID sectionId, String section, String row, int number,
                           int x, int y, long pricePaise, SeatStatus status) {
    }
}
