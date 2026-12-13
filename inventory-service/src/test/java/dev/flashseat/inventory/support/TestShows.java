package dev.flashseat.inventory.support;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import dev.flashseat.common.event.ShowCreated;

/** Builds show.created payloads for tests: one section, one row "A", seats numbered 1..n. */
public final class TestShows {

    private TestShows() {
    }

    public static ShowCreated showWithSeats(int seatCount) {
        UUID sectionId = UUID.randomUUID();
        List<ShowCreated.SeatInfo> seats = new ArrayList<>();
        for (int i = 1; i <= seatCount; i++) {
            seats.add(new ShowCreated.SeatInfo(UUID.randomUUID(), sectionId, "Gold", "A", i, i - 1, 0, 25_000));
        }
        Instant startsAt = Instant.now().plus(2, ChronoUnit.DAYS);
        return new ShowCreated(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), startsAt,
                Instant.now(), startsAt.minus(1, ChronoUnit.HOURS), false, seats);
    }

    public static List<UUID> seatIds(ShowCreated show) {
        return show.seats().stream().map(ShowCreated.SeatInfo::seatId).toList();
    }
}
