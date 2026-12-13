package dev.flashseat.inventory.redis;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Layer 1 of seat protection: atomic seat holds in Redis.
 *
 * <p>Wraps the two Lua scripts in {@code resources/scripts/}. Spring sends a
 * script to Redis once and afterwards calls it by its SHA-1 hash (EVALSHA),
 * so the script text isn't re-sent on every call.
 *
 * <p><b>Key format:</b> {@code seat:hold:{<showId>}:<seatId>}. The curly
 * braces are a Redis Cluster "hash tag": only the part inside {} decides which
 * cluster node stores the key. All seats of one show therefore live on the
 * same node, which is REQUIRED because a Lua script may only touch keys on one
 * node. On our single local Redis it changes nothing, but it means the design
 * already works on a cluster.
 */
@Component
public class SeatLockScripts {

    private static final RedisScript<Long> HOLD =
            RedisScript.of(new ClassPathResource("scripts/hold_seats.lua"), Long.class);
    private static final RedisScript<Long> RELEASE =
            RedisScript.of(new ClassPathResource("scripts/release_seats.lua"), Long.class);
    private static final RedisScript<Long> MARK_BOOKED =
            RedisScript.of(new ClassPathResource("scripts/mark_booked.lua"), Long.class);

    private final StringRedisTemplate redis;

    public SeatLockScripts(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** @return true if ALL seats were free and are now held by {@code bookingId}; false if nothing changed */
    public boolean holdAll(UUID showId, List<UUID> seatIds, UUID bookingId, Duration ttl) {
        Long result = redis.execute(HOLD, keys(showId, seatIds), bookingId.toString(),
                String.valueOf(ttl.toSeconds()));
        return Long.valueOf(1L).equals(result);
    }

    /** @return how many of the seats were released (only those still owned by {@code bookingId}) */
    public long releaseOwned(UUID showId, List<UUID> seatIds, UUID bookingId) {
        Long released = redis.execute(RELEASE, keys(showId, seatIds), bookingId.toString());
        return released == null ? 0 : released;
    }

    /** Sold seats: the keys stop expiring (see mark_booked.lua). @return how many keys were marked */
    public long markBooked(UUID showId, List<UUID> seatIds, UUID bookingId) {
        Long marked = redis.execute(MARK_BOOKED, keys(showId, seatIds), bookingId.toString());
        return marked == null ? 0 : marked;
    }

    public static String key(UUID showId, UUID seatId) {
        return "seat:hold:{" + showId + "}:" + seatId;
    }

    private static List<String> keys(UUID showId, List<UUID> seatIds) {
        return seatIds.stream().map(seatId -> key(showId, seatId)).toList();
    }
}
