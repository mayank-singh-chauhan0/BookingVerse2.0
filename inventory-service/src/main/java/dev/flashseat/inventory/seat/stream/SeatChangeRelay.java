package dev.flashseat.inventory.seat.stream;

import java.nio.charset.StandardCharsets;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import dev.flashseat.inventory.seat.service.SeatMapCache;
import tools.jackson.databind.json.JsonMapper;

/**
 * Fans seat changes out to EVERY inventory instance, through Redis pub/sub.
 *
 * <pre>
 *  instance A: hold() ─► SeatsChanged event ─(after commit)─► PUBLISH seat-changes
 *                                                                  │
 *               ┌──────────────────────────────────────────────────┼──────────────────┐
 *  instance A: onMessage ─► SeatStreams ─► its SSE clients   instance B: onMessage ─► its SSE clients
 * </pre>
 *
 * <p><b>Why not just push to local SSE clients?</b> With 3 instances behind a
 * load balancer, a browser watching show X is connected to ONE of them, but
 * the hold may happen on ANOTHER. Every instance must hear every change.
 *
 * <p><b>Why Redis pub/sub and not Kafka?</b> Pub/sub is fire-and-forget: if
 * an instance is down it misses messages, and that's fine here. A missed
 * seat-map update is cosmetic (the hold itself is safe in the database), and
 * a reconnecting browser reloads the map anyway. Kafka's durability would be
 * paid for and not used, and every instance would need its own consumer group.
 *
 * <p><b>Why after commit?</b> Publishing inside the transaction could announce
 * a hold that then rolls back. {@code @TransactionalEventListener} waits for
 * the commit; {@code fallbackExecution = true} also publishes when there is no
 * transaction (the sweeper publishes after its own transaction has ended).
 */
@Component
public class SeatChangeRelay implements MessageListener {

    public static final String CHANNEL = "inventory:seat-changes";

    private static final Logger log = LoggerFactory.getLogger(SeatChangeRelay.class);

    private final StringRedisTemplate redis;
    private final JsonMapper jsonMapper;
    private final SeatStreams streams;
    private final SeatMapCache seatMaps;

    public SeatChangeRelay(StringRedisTemplate redis, JsonMapper jsonMapper, SeatStreams streams,
                           SeatMapCache seatMaps) {
        this.redis = redis;
        this.jsonMapper = jsonMapper;
        this.streams = streams;
        this.seatMaps = seatMaps;
    }

    /** Outgoing: this instance changed seats. */
    @TransactionalEventListener(fallbackExecution = true)
    public void publish(SeatsChanged change) {
        try {
            redis.convertAndSend(CHANNEL, jsonMapper.writeValueAsString(change));
        } catch (RuntimeException e) {
            // Never fail the business operation because the live view couldn't be updated
            log.warn("Could not publish seat change for show {}: {}", change.showId(), e.toString());
        }
    }

    /** Incoming: some instance (maybe this one) changed seats. */
    @Override
    public void onMessage(Message message, byte[] pattern) {
        try {
            SeatsChanged change = jsonMapper.readValue(new String(message.getBody(), StandardCharsets.UTF_8),
                    SeatsChanged.class);
            // Evict first: a client that reacts to the event by reloading must get a fresh map
            seatMaps.evict(change.showId());
            streams.broadcast(change);
        } catch (RuntimeException e) {
            log.warn("Ignoring unreadable seat change message: {}", e.toString());
        }
    }
}
