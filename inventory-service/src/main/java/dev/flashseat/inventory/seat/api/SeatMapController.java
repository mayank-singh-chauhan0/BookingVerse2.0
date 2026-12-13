package dev.flashseat.inventory.seat.api;

import java.util.UUID;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import dev.flashseat.inventory.seat.api.dto.SeatMapResponse;
import dev.flashseat.inventory.seat.service.SeatMapCache;
import dev.flashseat.inventory.seat.stream.SeatStreams;

/**
 * Public seat map, as a snapshot and as a live stream.
 *
 * <p>Client recipe: open {@code /seats/stream} FIRST, and load {@code /seats}
 * when its "ready" event arrives. Loading the snapshot first would miss any
 * change made between the two calls.
 */
@RestController
public class SeatMapController {

    private final SeatMapCache seatMaps;
    private final SeatStreams seatStreams;

    public SeatMapController(SeatMapCache seatMaps, SeatStreams seatStreams) {
        this.seatMaps = seatMaps;
        this.seatStreams = seatStreams;
    }

    @GetMapping("/api/shows/{showId}/seats")
    public SeatMapResponse seatMap(@PathVariable UUID showId) {
        return seatMaps.get(showId);
    }

    /**
     * Live changes: event "seats" with {@code {showId, seatIds, status}}.
     * Public like the snapshot, so a browser's plain EventSource works (it
     * can't send an Authorization header).
     */
    @GetMapping(path = "/api/shows/{showId}/seats/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter seatStream(@PathVariable UUID showId) {
        return seatStreams.subscribe(showId);
    }
}
