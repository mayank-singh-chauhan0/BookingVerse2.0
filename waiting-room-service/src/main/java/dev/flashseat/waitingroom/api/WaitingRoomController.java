package dev.flashseat.waitingroom.api;

import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import dev.flashseat.common.security.CurrentUser;
import dev.flashseat.waitingroom.queue.QueueStatus;
import dev.flashseat.waitingroom.queue.WaitingRoomService;

/**
 * Waiting room API. The flow for a client:
 * <ol>
 *   <li>{@code POST /join} → WAITING (or NOT_REQUIRED: just book).</li>
 *   <li>Follow {@code GET /stream} (SSE) or poll {@code GET /status} until ADMITTED.</li>
 *   <li>Send the {@code admissionToken} as {@code X-Admission-Token} with POST /api/bookings.</li>
 * </ol>
 */
@RestController
@RequestMapping("/api/waiting-room/{showId}")
public class WaitingRoomController {

    private final WaitingRoomService waitingRoom;
    private final QueueStreams streams;

    public WaitingRoomController(WaitingRoomService waitingRoom, QueueStreams streams) {
        this.waitingRoom = waitingRoom;
        this.streams = streams;
    }

    /** Idempotent (joining again keeps your place), so no Idempotency-Key is needed. */
    @PostMapping("/join")
    public QueueStatus join(@PathVariable UUID showId, JwtAuthenticationToken authentication) {
        return waitingRoom.join(showId, userId(authentication));
    }

    @GetMapping("/status")
    public QueueStatus status(@PathVariable UUID showId, JwtAuthenticationToken authentication) {
        return waitingRoom.status(showId, userId(authentication));
    }

    /**
     * Live status: an event named "status" every second, ending with the one
     * that carries the admission token. (Browsers' EventSource can't send an
     * Authorization header; the Angular app will use a fetch-based SSE client
     * that can. See docs/stages/05-waiting-room.md.)
     */
    @GetMapping(path = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@PathVariable UUID showId, JwtAuthenticationToken authentication) {
        return streams.subscribe(showId, userId(authentication));
    }

    /** Give up your place. */
    @DeleteMapping
    public ResponseEntity<Void> leave(@PathVariable UUID showId, JwtAuthenticationToken authentication) {
        waitingRoom.leave(showId, userId(authentication));
        return ResponseEntity.noContent().build();
    }

    /** ADMIN: open the gates wider or narrower, live, e.g. when the backend copes better than expected. */
    @PutMapping("/rate")
    public ResponseEntity<Void> setRate(@PathVariable UUID showId, @Valid @RequestBody RateRequest request) {
        waitingRoom.setRate(showId, request.perSecond());
        return ResponseEntity.noContent().build();
    }

    public record RateRequest(@Min(1) @Max(10_000) int perSecond) {
    }

    private static String userId(JwtAuthenticationToken authentication) {
        return CurrentUser.from(authentication).userId();
    }
}
