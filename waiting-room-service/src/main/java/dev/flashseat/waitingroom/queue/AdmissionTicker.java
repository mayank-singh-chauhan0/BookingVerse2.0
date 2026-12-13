package dev.flashseat.waitingroom.queue;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import dev.flashseat.waitingroom.config.WaitingRoomProperties;
import dev.flashseat.waitingroom.queue.QueueStore.ShowConfig;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;

/**
 * The "turnstile": once per tick, lets the next batch of each open show's
 * queue through.
 *
 * <p><b>No ShedLock, on purpose.</b> Every instance runs this every tick. The
 * Lua script decides how many users the time since the LAST batch (on any
 * instance) is worth, using Redis's clock, atomically. Two instances ticking
 * at once admit the right number together, and if one instance dies the others
 * simply carry on. No lock to acquire, expire or lose.
 */
@Component
public class AdmissionTicker {

    private static final Logger log = LoggerFactory.getLogger(AdmissionTicker.class);

    private final QueueStore store;
    private final WaitingRoomProperties properties;
    private final Clock clock;
    private final MeterRegistry meters;

    /**
     * flashseat.waiting.room.size{show}: people in each show's queue. A
     * MultiGauge because the SET of shows changes: each tick replaces all rows,
     * so a show whose sale ended disappears from the graph instead of staying
     * at its last value forever.
     */
    private final MultiGauge queueSizes;

    public AdmissionTicker(QueueStore store, WaitingRoomProperties properties, Clock clock, MeterRegistry meters) {
        this.store = store;
        this.properties = properties;
        this.clock = clock;
        this.meters = meters;
        this.queueSizes = MultiGauge.builder("flashseat.waiting.room.size")
                .description("Users waiting in each show's queue")
                .register(meters);
    }

    @Scheduled(fixedRateString = "${flashseat.waiting-room.tick-interval-ms:1000}")
    public void tick() {
        List<MultiGauge.Row<?>> sizes = new ArrayList<>();
        for (String showId : store.activeShows()) {
            try {
                admit(UUID.fromString(showId));
                // Read once per tick and stored as a plain number. (A gauge that
                // called Redis itself would do so on every Prometheus scrape.)
                sizes.add(MultiGauge.Row.of(Tags.of("show", showId), store.queueSize(UUID.fromString(showId))));
            } catch (RuntimeException e) {
                // One show's problem must not stop the others' queues
                log.warn("Admission tick failed for show {}: {}", showId, e.toString());
            }
        }
        queueSizes.register(sizes, true); // true = overwrite: shows not in this list are removed
    }

    void admit(UUID showId) {
        Optional<ShowConfig> found = store.config(showId);
        Instant now = clock.instant();
        if (found.isEmpty() || now.isAfter(found.get().saleClosesAt())) {
            store.deactivate(showId);   // config expired or sale over: stop walking this show
            return;
        }
        ShowConfig config = found.get();
        if (now.isBefore(config.saleOpensAt())) {
            return;                     // the queue fills up, but nobody goes through yet
        }
        long admitted = store.admitNextBatch(showId, config, properties.admissionTtl(), properties.maxCatchUp());
        if (admitted > 0) {
            log.debug("Show {}: admitted {} user(s)", showId, admitted);
            // flashseat.waiting.room.admitted{show}: rate() of it = the real admission
            // rate, to compare with the configured one (and with seat holds per second)
            Counter.builder("flashseat.waiting.room.admitted")
                    .description("Users let through the waiting room")
                    .tag("show", showId.toString())
                    .register(meters)
                    .increment(admitted);
        }
    }
}
