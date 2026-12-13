package dev.flashseat.inventory.seat.stream;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * The open seat-map streams of THIS instance, grouped by show.
 *
 * <p>Each browser looking at a show's seat map holds one SSE connection. When
 * a seat change arrives (from {@link SeatChangeRelay}), it is sent to the
 * streams of that show only.
 *
 * <p>An open stream costs a connection, not a thread: {@link SseEmitter} is
 * async servlet I/O.
 */
@Component
public class SeatStreams {

    private final Map<UUID, Set<SseEmitter>> streamsByShow = new ConcurrentHashMap<>();
    private final Duration timeout;

    public SeatStreams(@Value("${flashseat.inventory.seat-stream-timeout:30m}") Duration timeout) {
        this.timeout = timeout;
    }

    public SseEmitter subscribe(UUID showId) {
        SseEmitter emitter = new SseEmitter(timeout.toMillis());
        Set<SseEmitter> streams = streamsByShow.computeIfAbsent(showId, id -> ConcurrentHashMap.newKeySet());
        streams.add(emitter);
        Runnable remove = () -> remove(showId, emitter);
        emitter.onCompletion(remove);
        emitter.onTimeout(remove);
        emitter.onError(error -> remove.run());
        // A first event straight away: tells the client the stream is live, so it
        // can now (re)load the full seat map without missing a change in between
        send(showId, emitter, SseEmitter.event().name("ready").data(showId.toString()));
        return emitter;
    }

    public void broadcast(SeatsChanged change) {
        Set<SseEmitter> streams = streamsByShow.get(change.showId());
        if (streams == null) {
            return;   // nobody on this instance is watching that show
        }
        for (SseEmitter emitter : streams) {
            send(change.showId(), emitter, SseEmitter.event().name("seats").data(change));
        }
    }

    /**
     * An SSE comment line every 20 s. Proxies and load balancers close
     * connections that stay silent too long (often 60 s); the heartbeat keeps
     * quiet shows' streams open, and reveals browsers that are gone (the write fails).
     */
    @Scheduled(fixedRateString = "${flashseat.inventory.seat-stream-heartbeat-ms:20000}")
    public void heartbeat() {
        streamsByShow.forEach((showId, streams) ->
                streams.forEach(emitter -> send(showId, emitter, SseEmitter.event().comment("keep-alive"))));
    }

    int openStreams(UUID showId) {
        Set<SseEmitter> streams = streamsByShow.get(showId);
        return streams == null ? 0 : streams.size();
    }

    private void send(UUID showId, SseEmitter emitter, SseEmitter.SseEventBuilder event) {
        try {
            emitter.send(event);
        } catch (IOException | IllegalStateException e) {
            // The browser went away: drop the stream
            remove(showId, emitter);
        }
    }

    private void remove(UUID showId, SseEmitter emitter) {
        streamsByShow.computeIfPresent(showId, (id, streams) -> {
            streams.remove(emitter);
            return streams.isEmpty() ? null : streams;   // no empty sets left behind
        });
    }
}
