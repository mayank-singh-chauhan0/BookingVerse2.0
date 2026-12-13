package dev.flashseat.inventory.seat.stream;

import java.util.List;
import java.util.UUID;

import dev.flashseat.inventory.seat.domain.SeatStatus;

/**
 * "These seats of this show now have this status": what the live seat map
 * needs. Published as a Spring application event by the code that changes
 * seats, relayed to every inventory instance through Redis, and pushed to
 * browsers over SSE.
 *
 * @param status the new status, or {@code null} meaning "some of these seats
 *               changed, I can't say exactly which: reload the seat map". Used
 *               for the rare partial release, rather than sending a wrong status.
 */
public record SeatsChanged(UUID showId, List<UUID> seatIds, SeatStatus status) {

    public static SeatsChanged refresh(UUID showId, List<UUID> seatIds) {
        return new SeatsChanged(showId, seatIds, null);
    }
}
