package dev.flashseat.waitingroom.queue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import dev.flashseat.common.error.ResourceNotFoundException;
import dev.flashseat.waitingroom.config.WaitingRoomProperties;
import dev.flashseat.waitingroom.queue.QueueStatus.State;
import dev.flashseat.waitingroom.queue.QueueStore.ShowConfig;

/**
 * The waiting room's rules. Stateless: everything lives in Redis
 * ({@link QueueStore}), so any instance can answer any user, and a restart
 * loses nothing.
 */
@Service
public class WaitingRoomService {

    private static final Logger log = LoggerFactory.getLogger(WaitingRoomService.class);

    /** Early joiners get a random place within this many ms before the sale opens (see {@link #placeInLine}). */
    private static final long PRE_QUEUE_SPREAD_MS = 1_000_000_000L;

    private final QueueStore store;
    private final AdmissionTokenIssuer tokens;
    private final WaitingRoomProperties properties;
    private final Clock clock;

    public WaitingRoomService(QueueStore store, AdmissionTokenIssuer tokens, WaitingRoomProperties properties,
                              Clock clock) {
        this.store = store;
        this.tokens = tokens;
        this.properties = properties;
        this.clock = clock;
    }

    /** A high-demand show was created: open its queue (people may join before the sale opens). */
    public void openQueue(UUID showId, Instant saleOpensAt, Instant saleClosesAt) {
        store.open(showId, properties.defaultRatePerSecond(), saleOpensAt, saleClosesAt);
        log.info("Waiting room open for show {} (admission from {}, {} users/s)", showId, saleOpensAt,
                properties.defaultRatePerSecond());
    }

    /**
     * Joins the queue. Idempotent: joining again keeps your place, and an
     * already admitted user just gets their admission back.
     */
    public QueueStatus join(UUID showId, String userId) {
        Optional<ShowConfig> config = store.config(showId);
        if (config.isEmpty()) {
            return QueueStatus.notRequired(showId);
        }
        if (activeAdmission(showId, userId).isEmpty()) {
            store.enqueue(showId, userId, placeInLine(config.get()), config.get());
        }
        return status(showId, userId);
    }

    public void leave(UUID showId, String userId) {
        store.remove(showId, userId);
    }

    public QueueStatus status(UUID showId, String userId) {
        Optional<ShowConfig> found = store.config(showId);
        if (found.isEmpty()) {
            return QueueStatus.notRequired(showId);
        }
        ShowConfig config = found.get();
        Instant now = clock.instant();
        long queueSize = store.queueSize(showId);

        Optional<Instant> admittedAt = activeAdmission(showId, userId);
        if (admittedAt.isPresent()) {
            // The token always expires at admittedAt + TTL: asking again doesn't extend it.
            // Whole seconds, because a JWT's "exp" has no milliseconds: the response and the token agree.
            Instant expiresAt = admittedAt.get().plus(properties.admissionTtl()).truncatedTo(ChronoUnit.SECONDS);
            String token = tokens.issue(userId, showId, now, expiresAt);
            return new QueueStatus(showId, State.ADMITTED, null, queueSize, 0L, config.saleOpensAt(), token,
                    expiresAt);
        }

        Optional<Long> rank = store.rank(showId, userId);
        if (rank.isEmpty()) {
            return new QueueStatus(showId, State.NOT_IN_QUEUE, null, queueSize, null, config.saleOpensAt(), null,
                    null);
        }
        long position = rank.get() + 1;
        return new QueueStatus(showId, State.WAITING, position, queueSize, estimateWait(position, config, now),
                config.saleOpensAt(), null, null);
    }

    public void setRate(UUID showId, int ratePerSecond) {
        if (store.config(showId).isEmpty()) {
            throw new ResourceNotFoundException("Waiting room", showId);
        }
        store.setRate(showId, ratePerSecond);
        log.info("Waiting room of show {}: rate set to {} users/s", showId, ratePerSecond);
    }

    /**
     * The score that decides the order of the queue (lowest goes first).
     *
     * <ul>
     *   <li><b>After the sale opens: arrival time.</b> First come, first served.</li>
     *   <li><b>Before it opens: a random place before everyone who comes later.</b>
     *       If the pre-queue were also first-come-first-served, the people
     *       (and bots) refreshing fastest at the moment the page goes live
     *       would always win. A lottery among everyone who showed up early is
     *       fairer and removes the incentive to hammer the site. Big ticket
     *       sellers do the same.</li>
     * </ul>
     */
    private double placeInLine(ShowConfig config) {
        long now = clock.millis();
        long opensAt = config.saleOpensAt().toEpochMilli();
        if (now >= opensAt) {
            return now;
        }
        return opensAt - 1 - ThreadLocalRandom.current().nextLong(PRE_QUEUE_SPREAD_MS);
    }

    /** position / rate, rounded up, plus the wait for the sale to open. A hint for the UI, not a promise. */
    private static long estimateWait(long position, ShowConfig config, Instant now) {
        long untilOpen = Math.max(0, Duration.between(now, config.saleOpensAt()).toSeconds());
        return untilOpen + (position + config.ratePerSecond() - 1) / config.ratePerSecond();
    }

    /** When the user was admitted, if that admission is still valid. */
    private Optional<Instant> activeAdmission(UUID showId, String userId) {
        Instant now = clock.instant();
        return store.admittedAt(showId, userId)
                .filter(admittedAt -> admittedAt.plus(properties.admissionTtl()).isAfter(now));
    }
}
