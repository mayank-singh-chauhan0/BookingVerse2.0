package dev.flashseat.waitingroom.queue;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import dev.flashseat.common.waitingroom.WaitingRoomContract;

/**
 * All of the waiting room's Redis access, in one class. Per show:
 *
 * <pre>
 *  wr:{showId}:config      hash        rate, saleOpensAt, saleClosesAt     (exists = "high-demand", read by the gateway)
 *  wr:{showId}:queue       sorted set  userId → place in line (lowest first)
 *  wr:{showId}:admitted    sorted set  userId → admitted at (ms)
 *  wr:{showId}:last-admit  string      when the last batch was admitted (ms, Redis clock)
 *  wr:shows                set         show ids with an open queue (walked by the AdmissionTicker)
 * </pre>
 *
 * Every per-show key expires an hour after the sale closes: the waiting room
 * cleans up after itself without a cleanup job.
 */
@Component
public class QueueStore {

    private static final RedisScript<Long> ADMIT =
            RedisScript.of(new ClassPathResource("scripts/admit.lua"), Long.class);
    private static final Duration KEEP_AFTER_SALE = Duration.ofHours(1);

    private static final String RATE = "rate";
    private static final String SALE_OPENS_AT = "saleOpensAt";
    private static final String SALE_CLOSES_AT = "saleClosesAt";

    private final StringRedisTemplate redis;

    public QueueStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** A high-demand show's queue settings. Times as Instants, stored as epoch millis. */
    public record ShowConfig(int ratePerSecond, Instant saleOpensAt, Instant saleClosesAt) {

        Instant keysExpireAt() {
            return saleClosesAt.plus(KEEP_AFTER_SALE);
        }
    }

    /**
     * Creates (or refreshes) a show's queue. Idempotent, so a redelivered
     * show.created changes nothing. {@code putIfAbsent} for the rate: an admin
     * may have changed it since, and a redelivery must not undo that.
     */
    public void open(UUID showId, int defaultRate, Instant saleOpensAt, Instant saleClosesAt) {
        String key = WaitingRoomContract.configKey(showId);
        redis.opsForHash().putIfAbsent(key, RATE, String.valueOf(defaultRate));
        redis.opsForHash().putAll(key, Map.of(
                SALE_OPENS_AT, String.valueOf(saleOpensAt.toEpochMilli()),
                SALE_CLOSES_AT, String.valueOf(saleClosesAt.toEpochMilli())));
        redis.expireAt(key, saleClosesAt.plus(KEEP_AFTER_SALE));
        redis.opsForSet().add(WaitingRoomContract.ACTIVE_SHOWS_KEY, showId.toString());
    }

    /** @return the show's config; empty if the show is not high-demand (or long over) */
    public Optional<ShowConfig> config(UUID showId) {
        Map<Object, Object> fields = redis.opsForHash().entries(WaitingRoomContract.configKey(showId));
        if (fields.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new ShowConfig(
                Integer.parseInt((String) fields.get(RATE)),
                Instant.ofEpochMilli(Long.parseLong((String) fields.get(SALE_OPENS_AT))),
                Instant.ofEpochMilli(Long.parseLong((String) fields.get(SALE_CLOSES_AT)))));
    }

    public void setRate(UUID showId, int ratePerSecond) {
        redis.opsForHash().put(WaitingRoomContract.configKey(showId), RATE, String.valueOf(ratePerSecond));
    }

    /** ZADD NX: joining again keeps your original place. @return true if newly added */
    public boolean enqueue(UUID showId, String userId, double placeInLine, ShowConfig config) {
        String key = WaitingRoomContract.queueKey(showId);
        Boolean added = redis.opsForZSet().addIfAbsent(key, userId, placeInLine);
        redis.expireAt(key, config.keysExpireAt());
        return Boolean.TRUE.equals(added);
    }

    public void remove(UUID showId, String userId) {
        redis.opsForZSet().remove(WaitingRoomContract.queueKey(showId), userId);
    }

    /** @return 0-based place in line, or empty if not in the queue */
    public Optional<Long> rank(UUID showId, String userId) {
        return Optional.ofNullable(redis.opsForZSet().rank(WaitingRoomContract.queueKey(showId), userId));
    }

    public long queueSize(UUID showId) {
        Long size = redis.opsForZSet().zCard(WaitingRoomContract.queueKey(showId));
        return size == null ? 0 : size;
    }

    /** @return when the user was admitted, or empty if they haven't been (or it was forgotten) */
    public Optional<Instant> admittedAt(UUID showId, String userId) {
        Double score = redis.opsForZSet().score(WaitingRoomContract.admittedKey(showId), userId);
        return Optional.ofNullable(score).map(ms -> Instant.ofEpochMilli(ms.longValue()));
    }

    /** Runs admit.lua. @return how many users were admitted */
    public long admitNextBatch(UUID showId, ShowConfig config, Duration admissionTtl, Duration maxCatchUp) {
        Long admitted = redis.execute(ADMIT,
                List.of(WaitingRoomContract.queueKey(showId), WaitingRoomContract.admittedKey(showId),
                        WaitingRoomContract.lastAdmitKey(showId)),
                String.valueOf(config.ratePerSecond()), String.valueOf(admissionTtl.toMillis()),
                String.valueOf(maxCatchUp.toMillis()), String.valueOf(config.keysExpireAt().toEpochMilli()));
        return admitted == null ? 0 : admitted;
    }

    public Set<String> activeShows() {
        Set<String> shows = redis.opsForSet().members(WaitingRoomContract.ACTIVE_SHOWS_KEY);
        return shows == null ? Set.of() : shows;
    }

    public void deactivate(UUID showId) {
        redis.opsForSet().remove(WaitingRoomContract.ACTIVE_SHOWS_KEY, showId.toString());
    }
}
