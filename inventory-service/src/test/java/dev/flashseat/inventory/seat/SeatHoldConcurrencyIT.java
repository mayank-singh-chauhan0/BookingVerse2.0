package dev.flashseat.inventory.seat;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import dev.flashseat.common.event.ShowCreated;
import dev.flashseat.inventory.redis.SeatLockScripts;
import dev.flashseat.inventory.seat.domain.SeatStatus;
import dev.flashseat.inventory.seat.domain.ShowSeat;
import dev.flashseat.inventory.seat.domain.ShowSeatId;
import dev.flashseat.inventory.seat.repository.ShowSeatRepository;
import dev.flashseat.inventory.seat.service.SeatHoldService;
import dev.flashseat.inventory.seat.service.ShowSeatInitializer;
import dev.flashseat.inventory.support.TestShows;
import dev.flashseat.inventory.support.TestcontainersConfiguration;

/**
 * THE most important tests in FlashSeat: "no seat is ever sold twice",
 * proven against real Redis and real Postgres under real concurrency.
 *
 * <p>Each test creates its own brand-new show (random ids), so tests never
 * see each other's data and need no cleanup.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class SeatHoldConcurrencyIT {

    @Autowired
    SeatHoldService seatHoldService;
    @Autowired
    ShowSeatInitializer showSeatInitializer;
    @Autowired
    ShowSeatRepository showSeatRepository;
    @Autowired
    StringRedisTemplate redis;
    @Autowired
    JdbcTemplate jdbcTemplate;
    @Autowired
    TransactionTemplate transactionTemplate;

    @Test
    void onlyOneUserCanHoldASeat_under500ConcurrentRequests() throws Exception {
        ShowCreated show = createShow(1);
        UUID seat = show.seats().getFirst().seatId();
        int threads = 500;
        CountDownLatch startSignal = new CountDownLatch(1);
        Map<UUID, Boolean> results = new ConcurrentHashMap<>();

        // One virtual thread per request: cheap enough to really run 500 at once
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    UUID bookingId = UUID.randomUUID();
                    startSignal.await();   // everyone waits here...
                    results.put(bookingId, seatHoldService.hold(show.showId(), List.of(seat), bookingId));
                    return null;
                }));
            }
            startSignal.countDown();       // ...then all 500 go at the same moment
            for (Future<?> future : futures) {
                future.get();              // re-throws any exception from inside a thread
            }
        }

        List<UUID> winners = results.entrySet().stream().filter(Map.Entry::getValue).map(Map.Entry::getKey).toList();
        assertThat(results).hasSize(threads);
        assertThat(winners).as("exactly one booking may win the seat").hasSize(1);

        UUID winner = winners.getFirst();
        ShowSeat row = seat(show, seat);
        assertThat(row.getStatus()).isEqualTo(SeatStatus.HELD);
        assertThat(row.getBookingId()).isEqualTo(winner);
        assertThat(showSeatRepository.countByIdShowIdAndStatus(show.showId(), SeatStatus.HELD)).isEqualTo(1);
        assertThat(redis.opsForValue().get(SeatLockScripts.key(show.showId(), seat))).isEqualTo(winner.toString());
    }

    /**
     * Many bookings ask for overlapping groups of 2-4 adjacent seats at once.
     * All-or-nothing must hold: a winner has ALL its seats, a loser has NONE.
     */
    @Test
    void overlappingMultiSeatRequestsNeverPartiallySucceed() throws Exception {
        ShowCreated show = createShow(10);
        List<UUID> allSeats = TestShows.seatIds(show);
        Map<UUID, List<UUID>> requested = new ConcurrentHashMap<>();
        Map<UUID, Boolean> results = new ConcurrentHashMap<>();
        CountDownLatch startSignal = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 300; i++) {
                int size = ThreadLocalRandom.current().nextInt(2, 5);
                int start = ThreadLocalRandom.current().nextInt(0, allSeats.size() - size + 1);
                List<UUID> seats = allSeats.subList(start, start + size);
                UUID bookingId = UUID.randomUUID();
                requested.put(bookingId, seats);
                futures.add(pool.submit(() -> {
                    startSignal.await();
                    results.put(bookingId, seatHoldService.hold(show.showId(), seats, bookingId));
                    return null;
                }));
            }
            startSignal.countDown();
            for (Future<?> future : futures) {
                future.get();
            }
        }

        Map<UUID, UUID> ownerBySeat = new HashMap<>();
        for (ShowSeat row : showSeatRepository.findByIdShowIdOrderByYAscXAsc(show.showId())) {
            if (row.getStatus() == SeatStatus.HELD) {
                ownerBySeat.put(row.getId().seatId(), row.getBookingId());
            }
        }
        long winners = results.values().stream().filter(won -> won).count();
        assertThat(winners).as("at least one request must win").isPositive();

        results.forEach((bookingId, won) -> {
            List<UUID> seats = requested.get(bookingId);
            if (won) {
                assertThat(seats).as("winner %s must hold ALL its seats", bookingId)
                        .allMatch(seat -> bookingId.equals(ownerBySeat.get(seat)));
            } else {
                assertThat(seats).as("loser %s must hold NONE of its seats", bookingId)
                        .noneMatch(seat -> bookingId.equals(ownerBySeat.get(seat)));
            }
        });
        // And no seat is counted twice: held seats == sum of the winners' seat counts
        int seatsOfWinners = results.entrySet().stream().filter(Map.Entry::getValue)
                .mapToInt(e -> requested.get(e.getKey()).size()).sum();
        assertThat(ownerBySeat).hasSize(seatsOfWinners);
    }

    /**
     * Layer 2 in action: Redis "forgets" a hold (as after a restart without
     * persistence), so Redis lets a second booking through. The database
     * must still refuse, and the second booking's Redis key must be cleaned up.
     */
    @Test
    void databaseRefusesDoubleHoldEvenIfRedisLostTheHold() {
        ShowCreated show = createShow(1);
        UUID seat = show.seats().getFirst().seatId();
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        assertThat(seatHoldService.hold(show.showId(), List.of(seat), first)).isTrue();

        redis.delete(SeatLockScripts.key(show.showId(), seat));   // Redis loses its data

        assertThat(seatHoldService.hold(show.showId(), List.of(seat), second)).isFalse();
        assertThat(seat(show, seat).getBookingId()).isEqualTo(first);
        assertThat(redis.hasKey(SeatLockScripts.key(show.showId(), seat))).as("loser's Redis hold is undone")
                .isFalse();
    }

    /**
     * Layer 2 ALONE under concurrency: Redis is bypassed entirely and 200
     * threads run the conditional UPDATE against the same seat at once.
     * Postgres's row locking must still let exactly one of them through.
     * This proves the safety net doesn't rely on Redis having filtered first.
     */
    @Test
    void databaseLayerAloneAllowsExactlyOneHolder_under200ConcurrentTransactions() throws Exception {
        ShowCreated show = createShow(1);
        UUID seat = show.seats().getFirst().seatId();
        CountDownLatch startSignal = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 200; i++) {
                futures.add(pool.submit(() -> {
                    startSignal.await();
                    Instant now = Instant.now();
                    return transactionTemplate.execute(tx -> showSeatRepository.holdSeats(show.showId(),
                            List.of(seat), UUID.randomUUID(), now.plusSeconds(420), now));
                }));
            }
            startSignal.countDown();
        }

        int successfulUpdates = 0;
        for (Future<Integer> future : futures) {
            successfulUpdates += future.get();
        }
        assertThat(successfulUpdates).as("rows updated across all 200 transactions").isEqualTo(1);
    }

    @Test
    void onlyTheOwnerCanReleaseAHold() {
        ShowCreated show = createShow(2);
        List<UUID> seats = TestShows.seatIds(show);
        UUID owner = UUID.randomUUID();
        UUID stranger = UUID.randomUUID();
        assertThat(seatHoldService.hold(show.showId(), seats, owner)).isTrue();

        assertThat(seatHoldService.release(show.showId(), seats, stranger)).isZero();
        assertThat(seat(show, seats.getFirst()).getStatus()).isEqualTo(SeatStatus.HELD);

        assertThat(seatHoldService.release(show.showId(), seats, owner)).isEqualTo(2);
        assertThat(seat(show, seats.getFirst()).getStatus()).isEqualTo(SeatStatus.AVAILABLE);
        assertThat(redis.hasKey(SeatLockScripts.key(show.showId(), seats.getFirst()))).isFalse();

        // Released seats can be held again
        assertThat(seatHoldService.hold(show.showId(), seats, stranger)).isTrue();
    }

    /** A hold that ran out (Redis key expired, held_until in the past) doesn't block the seat. */
    @Test
    void expiredHoldCanBeTakenOverByAnotherBooking() {
        ShowCreated show = createShow(1);
        UUID seat = show.seats().getFirst().seatId();
        UUID first = UUID.randomUUID();
        assertThat(seatHoldService.hold(show.showId(), List.of(seat), first)).isTrue();

        // Fast-forward 7 minutes: Redis TTL ran out and held_until is in the past
        redis.delete(SeatLockScripts.key(show.showId(), seat));
        jdbcTemplate.update("UPDATE show_seat SET held_until = ? WHERE show_id = ? AND seat_id = ?",
                Timestamp.from(Instant.now().minusSeconds(1)), show.showId(), seat);

        UUID second = UUID.randomUUID();
        assertThat(seatHoldService.hold(show.showId(), List.of(seat), second)).isTrue();
        assertThat(seat(show, seat).getBookingId()).isEqualTo(second);
    }

    @Test
    void holdingASeatThatDoesNotExistFailsAndLeavesNothingBehind() {
        ShowCreated show = createShow(1);
        UUID realSeat = show.seats().getFirst().seatId();
        UUID unknownSeat = UUID.randomUUID();

        assertThat(seatHoldService.hold(show.showId(), List.of(realSeat, unknownSeat), UUID.randomUUID())).isFalse();
        assertThat(seat(show, realSeat).getStatus()).as("all-or-nothing: the real seat is not held either")
                .isEqualTo(SeatStatus.AVAILABLE);
        assertThat(redis.hasKey(SeatLockScripts.key(show.showId(), realSeat))).isFalse();
    }

    private ShowCreated createShow(int seats) {
        ShowCreated show = TestShows.showWithSeats(seats);
        showSeatInitializer.createSeats(show);
        return show;
    }

    private ShowSeat seat(ShowCreated show, UUID seatId) {
        return showSeatRepository.findById(new ShowSeatId(show.showId(), seatId)).orElseThrow();
    }
}
