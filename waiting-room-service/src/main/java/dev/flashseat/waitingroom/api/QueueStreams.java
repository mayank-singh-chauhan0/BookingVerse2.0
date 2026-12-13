package dev.flashseat.waitingroom.api;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import dev.flashseat.waitingroom.config.WaitingRoomProperties;
import dev.flashseat.waitingroom.queue.QueueStatus;
import dev.flashseat.waitingroom.queue.WaitingRoomService;

/**
 * Live queue position over Server-Sent Events.
 *
 * <p><b>Why SSE and not WebSockets?</b> The data only flows one way (server →
 * browser), SSE is plain HTTP (passes through the gateway, proxies and load
 * balancers untouched), and browsers reconnect automatically.
 *
 * <p><b>Why poll Redis once a second instead of pushing on every change?</b>
 * In a flash sale, positions change for EVERYONE every second (the head of the
 * line moves). Pushing per change would be thousands of events per second per
 * user; one status per user per second is enough for a progress bar.
 *
 * <p><b>Cost per waiting user:</b> one open connection, NOT one thread. An
 * {@link SseEmitter} is async servlet I/O: the request thread is released as
 * soon as the controller returns. The tick below runs on the scheduler thread.
 *
 * <p>Connections are local to this instance; the state is in Redis, so a user
 * who reconnects to another instance just carries on.
 */
@Component
public class QueueStreams {

    private static final Logger log = LoggerFactory.getLogger(QueueStreams.class);

    private record Subscriber(UUID showId, String userId) {
    }

    private final Map<SseEmitter, Subscriber> subscribers = new ConcurrentHashMap<>();
    private final WaitingRoomService waitingRoom;
    private final WaitingRoomProperties properties;

    public QueueStreams(WaitingRoomService waitingRoom, WaitingRoomProperties properties) {
        this.waitingRoom = waitingRoom;
        this.properties = properties;
    }

    public SseEmitter subscribe(UUID showId, String userId) {
        SseEmitter emitter = new SseEmitter(properties.streamTimeout().toMillis());
        Subscriber subscriber = new Subscriber(showId, userId);
        // Whatever ends the stream (client gone, timeout, error), stop tracking it
        emitter.onCompletion(() -> subscribers.remove(emitter));
        emitter.onTimeout(() -> subscribers.remove(emitter));
        emitter.onError(error -> subscribers.remove(emitter));
        subscribers.put(emitter, subscriber);
        push(emitter, subscriber);   // the first status right away, not after up to a second
        return emitter;
    }

    @Scheduled(fixedRateString = "${flashseat.waiting-room.stream-interval-ms:1000}")
    public void pushAll() {
        subscribers.forEach(this::push);
    }

    int openStreams() {
        return subscribers.size();
    }

    private void push(SseEmitter emitter, Subscriber subscriber) {
        try {
            QueueStatus status = waitingRoom.status(subscriber.showId(), subscriber.userId());
            emitter.send(SseEmitter.event().name("status").data(status));
            if (status.isFinal()) {
                // Admitted (token sent) or no queue needed: nothing more will change
                subscribers.remove(emitter);
                emitter.complete();
            }
        } catch (IOException | IllegalStateException e) {
            // The browser went away (or the emitter already completed): forget it
            subscribers.remove(emitter);
        } catch (RuntimeException e) {
            // Redis hiccup: keep the stream, try again next tick
            log.warn("Could not compute queue status for show {}: {}", subscriber.showId(), e.toString());
        }
    }
}
