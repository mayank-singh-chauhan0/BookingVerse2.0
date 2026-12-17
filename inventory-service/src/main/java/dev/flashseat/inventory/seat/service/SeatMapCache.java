package dev.flashseat.inventory.seat.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import dev.flashseat.inventory.seat.api.dto.SeatMapResponse;

/**
 * A short-lived, in-memory cache in front of {@link SeatMapService}.
 *
 * <p>In a flash sale thousands of people load the SAME seat map in the same
 * second. Without this, each of them made Postgres read 500 rows and held a
 * database connection that the seat holds needed.
 *
 * <h2>How it stays correct</h2>
 * <ul>
 *   <li><b>Single flight:</b> the first request loads the map; requests that
 *       arrive meanwhile wait for that same result instead of each starting
 *       their own query (the "cache stampede" problem).</li>
 *   <li><b>Evicted on every seat change</b> ({@code SeatChangeRelay}), on every
 *       instance, BEFORE the change goes out to the live streams. So the client
 *       recipe "open the stream, then load the map" still can't miss a change.</li>
 *   <li><b>Short TTL</b> as the safety net: pub/sub messages can get lost, and a
 *       hold that runs out makes no event until the sweeper sees it.</li>
 *   <li><b>Only a picture.</b> Holding a seat never looks at this cache: Redis and
 *       the database decide. A stale map can cost a customer a "sorry, taken",
 *       never sell a seat twice.</li>
 * </ul>
 *
 * <h2>Why in memory and not in Redis, as first planned?</h2>
 * The map of 500 seats is 110 KB. From Redis, every request would still copy
 * and parse 110 KB. In memory it's free, and every instance already hears
 * about every change through pub/sub, so each one can keep its own copy right.
 *
 * <h2>Why not {@code @Cacheable(sync = true)} with Caffeine?</h2>
 * It keeps other threads waiting INSIDE a {@code synchronized} block while the
 * value loads. On Java 21 through 23, a virtual thread blocked there pins its carrier
 * thread (one per CPU). Sixteen waiting requests would pin all of them, and no
 * other virtual thread could run, including one holding the database connection
 * the loader is waiting for: the service freezes. Waiting on a
 * {@link CompletableFuture} parks the virtual thread without pinning.
 */
@Component
public class SeatMapCache {

    private record Entry(Instant loadedAt, CompletableFuture<SeatMapResponse> map) {
    }

    private final ConcurrentMap<UUID, Entry> entries = new ConcurrentHashMap<>();
    private final SeatMapService seatMapService;
    private final Clock clock;
    private final Duration ttl;

    public SeatMapCache(SeatMapService seatMapService, Clock clock,
                        @Value("${flashseat.inventory.seat-map-cache-ttl:1s}") Duration ttl) {
        this.seatMapService = seatMapService;
        this.clock = clock;
        this.ttl = ttl;
    }

    public SeatMapResponse get(UUID showId) {
        // Cheap and atomic: decides who loads. The loading itself happens outside compute().
        Entry mine = new Entry(clock.instant(), new CompletableFuture<>());
        Entry current = entries.compute(showId, (id, existing) -> isFresh(existing) ? existing : mine);
        if (current == mine) {
            load(showId, mine);
        }
        try {
            return current.map().join();
        } catch (CompletionException e) {
            // Unwrap, so "show not found" is still a 404 for everyone who waited
            if (e.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw e;
        }
    }

    /**
     * A seat changed. A load that is running right now may have read the old state:
     * its entry is removed too, so only the requests already waiting for it get it,
     * and the next request loads again.
     */
    public void evict(UUID showId) {
        entries.remove(showId);
    }

    /** Shows nobody looks at any more shouldn't stay in memory. */
    @Scheduled(fixedDelay = 60_000)
    public void removeExpired() {
        entries.values().removeIf(entry -> !isFresh(entry));
    }

    int size() {
        return entries.size();
    }

    private void load(UUID showId, Entry mine) {
        try {
            mine.map().complete(seatMapService.seatMap(showId));
        } catch (Throwable e) {
            // Never cache a failure, and never leave the others waiting forever
            entries.remove(showId, mine);
            mine.map().completeExceptionally(e);
        }
    }

    private boolean isFresh(Entry entry) {
        return entry != null && clock.instant().isBefore(entry.loadedAt().plus(ttl));
    }
}
