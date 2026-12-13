package dev.flashseat.common.event;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Payload of {@code show.created}: published by event-catalog-service,
 * consumed by inventory-service, which creates one {@code show_seat} row per seat.
 *
 * <p>Why does the event carry every seat (label, position, price) instead of
 * just the showId? Because of database-per-service: inventory may NOT read
 * catalog's tables, and calling catalog over HTTP would couple the two services
 * at runtime. The event is self-contained, so inventory can build its own copy
 * (a "read model") and serve the seat map alone, even if catalog is down.
 *
 * <p>Size check: about 200 bytes per seat as JSON, so a 500-seat cinema hall is
 * around 100 KB. Kafka's default message limit is 1 MB, so this works up to a few
 * thousand seats. A stadium would need a different design (see the Stage 2 doc).
 */
public record ShowCreated(
        UUID showId,
        UUID eventId,
        UUID venueId,
        Instant startsAt,
        Instant saleOpensAt,
        Instant saleClosesAt,
        boolean highDemand,
        List<SeatInfo> seats) {

    /** One seat of the show, with everything the seat map needs to draw it. */
    public record SeatInfo(
            UUID seatId,
            UUID sectionId,
            String sectionName,
            String rowLabel,
            int seatNumber,
            int x,
            int y,
            long pricePaise) {
    }
}
