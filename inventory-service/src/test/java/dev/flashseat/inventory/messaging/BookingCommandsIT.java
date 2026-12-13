package dev.flashseat.inventory.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.testcontainers.kafka.KafkaContainer;

import dev.flashseat.common.event.EventEnvelope;
import dev.flashseat.common.event.EventEnvelopes;
import dev.flashseat.common.event.SagaEvents.BookingConfirm;
import dev.flashseat.common.event.SagaEvents.BookingCreated;
import dev.flashseat.common.event.SagaEvents.HoldFailure;
import dev.flashseat.common.event.SagaEvents.SeatsBookFailed;
import dev.flashseat.common.event.SagaEvents.SeatsBooked;
import dev.flashseat.common.event.SagaEvents.SeatsHeld;
import dev.flashseat.common.event.SagaEvents.SeatsHoldFailed;
import dev.flashseat.common.event.SagaEvents.SeatsRelease;
import dev.flashseat.common.event.SagaEvents.SeatsReleased;
import dev.flashseat.common.event.ShowCreated;
import dev.flashseat.common.event.Topics;
import dev.flashseat.inventory.redis.SeatLockScripts;
import dev.flashseat.inventory.seat.domain.SeatStatus;
import dev.flashseat.inventory.seat.domain.ShowSeat;
import dev.flashseat.inventory.seat.repository.ShowSeatRepository;
import dev.flashseat.inventory.seat.service.HoldExpirySweeper;
import dev.flashseat.inventory.seat.service.SeatBookingService;
import dev.flashseat.inventory.seat.service.SeatHoldService;
import dev.flashseat.inventory.seat.service.ShowSeatInitializer;
import dev.flashseat.inventory.support.TestShows;
import dev.flashseat.inventory.support.TestcontainersConfiguration;
import dev.flashseat.inventory.support.TopicProbe;
import tools.jackson.databind.json.JsonMapper;

/**
 * Inventory's side of the booking saga, end to end on real Kafka, Postgres and Redis.
 *
 * <p>The test plays booking-service: it publishes commands (booking.created,
 * booking.confirm, seats.release) and checks inventory's replies on the reply
 * topics, plus the seat rows and Redis keys behind them.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BookingCommandsIT {

    @Autowired
    KafkaTemplate<String, String> kafkaTemplate;
    @Autowired
    KafkaContainer kafka;
    @Autowired
    JsonMapper jsonMapper;
    @Autowired
    ShowSeatInitializer showSeatInitializer;
    @Autowired
    ShowSeatRepository showSeatRepository;
    @Autowired
    SeatHoldService seatHoldService;
    @Autowired
    SeatBookingService seatBookingService;
    @Autowired
    HoldExpirySweeper sweeper;
    @Autowired
    StringRedisTemplate redis;
    @Autowired
    JdbcTemplate jdbcTemplate;

    TopicProbe replies;

    @BeforeAll
    void startProbe() {
        replies = new TopicProbe(kafka.getBootstrapServers(), Topics.SEATS_HELD, Topics.SEATS_HOLD_FAILED,
                Topics.SEATS_BOOKED, Topics.SEATS_BOOK_FAILED, Topics.SEATS_RELEASED);
    }

    @AfterAll
    void stopProbe() {
        replies.close();
    }

    @Test
    void bookingCreatedHoldsTheSeatsAndRepliesWithPricesAndExpiry() {
        ShowCreated show = createShow(TestShows.showWithSeats(5));
        List<UUID> seats = TestShows.seatIds(show).subList(0, 2);
        UUID bookingId = UUID.randomUUID();

        send(Topics.BOOKING_CREATED, bookingId, new BookingCreated(bookingId, show.showId(), "user-1", seats));

        SeatsHeld held = read(replies.await(Topics.SEATS_HELD, bookingId), SeatsHeld.class);
        assertThat(held.seats()).extracting(SeatsHeld.HeldSeat::seatId).containsExactlyElementsOf(seats);
        assertThat(held.totalPaise()).isEqualTo(2 * 25_000);
        assertThat(held.heldUntil()).isAfter(Instant.now().plus(6, ChronoUnit.MINUTES));
        assertThat(showSeatRepository.findByIdShowIdAndIdSeatIdIn(show.showId(), seats))
                .allMatch(seat -> seat.getStatus() == SeatStatus.HELD && bookingId.equals(seat.getBookingId()));
    }

    @Test
    void seatsTakenByAnotherBookingAreRefused() {
        ShowCreated show = createShow(TestShows.showWithSeats(3));
        List<UUID> seats = TestShows.seatIds(show);
        seatHoldService.hold(show.showId(), seats.subList(0, 1), UUID.randomUUID());

        UUID bookingId = UUID.randomUUID();
        send(Topics.BOOKING_CREATED, bookingId, new BookingCreated(bookingId, show.showId(), "user-1", seats));

        SeatsHoldFailed failed = read(replies.await(Topics.SEATS_HOLD_FAILED, bookingId), SeatsHoldFailed.class);
        assertThat(failed.reason()).isEqualTo(HoldFailure.SEATS_UNAVAILABLE);
        // All-or-nothing: the two free seats must NOT be left held by the refused booking
        assertThat(showSeatRepository.countByIdShowIdAndStatus(show.showId(), SeatStatus.AVAILABLE)).isEqualTo(2);
    }

    @Test
    void holdsAreRefusedBeforeTheSaleOpensAndForUnknownShows() {
        ShowCreated base = TestShows.showWithSeats(2);
        Instant tomorrow = Instant.now().plus(1, ChronoUnit.DAYS);
        ShowCreated notYetOnSale = createShow(new ShowCreated(base.showId(), base.eventId(), base.venueId(),
                base.startsAt(), tomorrow, base.saleClosesAt(), false, base.seats()));

        UUID early = UUID.randomUUID();
        send(Topics.BOOKING_CREATED, early,
                new BookingCreated(early, notYetOnSale.showId(), "user-1", TestShows.seatIds(notYetOnSale)));
        UUID unknown = UUID.randomUUID();
        send(Topics.BOOKING_CREATED, unknown,
                new BookingCreated(unknown, UUID.randomUUID(), "user-1", List.of(UUID.randomUUID())));

        assertThat(read(replies.await(Topics.SEATS_HOLD_FAILED, early), SeatsHoldFailed.class).reason())
                .isEqualTo(HoldFailure.SALE_NOT_OPEN);
        assertThat(read(replies.await(Topics.SEATS_HOLD_FAILED, unknown), SeatsHoldFailed.class).reason())
                .isEqualTo(HoldFailure.UNKNOWN_SHOW);
    }

    @Test
    void tooManySeatsIsAnInvalidRequestReplyNotAnEndlessRetry() {
        ShowCreated show = createShow(TestShows.showWithSeats(7));
        UUID bookingId = UUID.randomUUID();
        send(Topics.BOOKING_CREATED, bookingId,
                new BookingCreated(bookingId, show.showId(), "user-1", TestShows.seatIds(show)));

        assertThat(read(replies.await(Topics.SEATS_HOLD_FAILED, bookingId), SeatsHoldFailed.class).reason())
                .isEqualTo(HoldFailure.INVALID_REQUEST);
    }

    /**
     * At-least-once delivery: the SAME message (same eventId) twice must be
     * processed once, so exactly one reply goes out.
     */
    @Test
    void aRedeliveredCommandIsProcessedOnlyOnce() {
        ShowCreated show = createShow(TestShows.showWithSeats(3));
        UUID bookingId = UUID.randomUUID();
        String sameMessage = json(Topics.BOOKING_CREATED, bookingId,
                new BookingCreated(bookingId, show.showId(), "user-1", TestShows.seatIds(show).subList(0, 1)));

        kafkaTemplate.send(Topics.BOOKING_CREATED, bookingId.toString(), sameMessage);
        kafkaTemplate.send(Topics.BOOKING_CREATED, bookingId.toString(), sameMessage);

        replies.await(Topics.SEATS_HELD, bookingId);
        await().atMost(Duration.ofSeconds(30)).until(() -> jdbcTemplate.queryForObject(
                "SELECT count(*) FROM processed_event WHERE consumer = 'inventory.booking.created' AND event_id = ?",
                Long.class, eventIdOf(sameMessage)) == 1);
        replies.drain(Duration.ofSeconds(3));
        assertThat(replies.all(Topics.SEATS_HELD, bookingId.toString())).hasSize(1);
    }

    /** Holding seats you already hold succeeds again (a NEW message for the same booking, e.g. a retry). */
    @Test
    void reHoldingYourOwnSeatsSucceeds() {
        ShowCreated show = createShow(TestShows.showWithSeats(2));
        UUID bookingId = UUID.randomUUID();
        List<UUID> seats = TestShows.seatIds(show);

        assertThat(seatHoldService.hold(show.showId(), seats, bookingId)).isTrue();
        assertThat(seatHoldService.hold(show.showId(), seats, bookingId)).isTrue();
        assertThat(seatHoldService.hold(show.showId(), seats, UUID.randomUUID())).isFalse();
    }

    @Test
    void confirmTurnsTheHoldIntoABookingAndTheRedisKeysStopExpiring() {
        ShowCreated show = createShow(TestShows.showWithSeats(2));
        UUID bookingId = UUID.randomUUID();
        List<UUID> seats = TestShows.seatIds(show);
        seatHoldService.hold(show.showId(), seats, bookingId);

        send(Topics.BOOKING_CONFIRM, bookingId, new BookingConfirm(bookingId, show.showId(), seats));

        SeatsBooked booked = read(replies.await(Topics.SEATS_BOOKED, bookingId), SeatsBooked.class);
        assertThat(booked.seatIds()).containsExactlyElementsOf(seats);
        assertThat(showSeatRepository.findByIdShowIdAndIdSeatIdIn(show.showId(), seats))
                .allMatch(seat -> seat.getStatus() == SeatStatus.BOOKED && seat.getHeldUntil() == null);
        // TTL -1 = the key exists and never expires
        assertThat(redis.getExpire(SeatLockScripts.key(show.showId(), seats.getFirst()))).isEqualTo(-1L);
    }

    /**
     * The rare bad case: our hold was lost (expired and swept) and someone else
     * took a seat before the confirm arrived. Inventory must say so, so booking
     * can refund, and must give back the seat it still had.
     */
    @Test
    void confirmFailsWhenTheSeatsAreNoLongerHeldByTheBooking() {
        ShowCreated show = createShow(TestShows.showWithSeats(2));
        List<UUID> seats = TestShows.seatIds(show);
        UUID late = UUID.randomUUID();
        seatHoldService.hold(show.showId(), seats, late);
        // Simulate "the hold of seat 1 ran out and another customer took it"
        seatHoldService.release(show.showId(), seats.subList(0, 1), late);
        seatHoldService.hold(show.showId(), seats.subList(0, 1), UUID.randomUUID());

        send(Topics.BOOKING_CONFIRM, late, new BookingConfirm(late, show.showId(), seats));

        read(replies.await(Topics.SEATS_BOOK_FAILED, late), SeatsBookFailed.class);
        assertThat(showSeatRepository.findByIdShowIdAndIdSeatIdIn(show.showId(), seats))
                .noneMatch(seat -> late.equals(seat.getBookingId()));
    }

    @Test
    void releaseFreesTheSeatsAndAnnouncesIt() {
        ShowCreated show = createShow(TestShows.showWithSeats(3));
        UUID bookingId = UUID.randomUUID();
        List<UUID> seats = TestShows.seatIds(show).subList(0, 2);
        seatHoldService.hold(show.showId(), seats, bookingId);

        send(Topics.SEATS_RELEASE, bookingId, new SeatsRelease(bookingId, show.showId(), seats, "CANCELLED"));

        SeatsReleased released = read(replies.await(Topics.SEATS_RELEASED, show.showId()), SeatsReleased.class);
        assertThat(released.bookingId()).isEqualTo(bookingId);
        assertThat(released.reason()).isEqualTo("CANCELLED");
        assertThat(showSeatRepository.countByIdShowIdAndStatus(show.showId(), SeatStatus.AVAILABLE)).isEqualTo(3);
        assertThat(redis.hasKey(SeatLockScripts.key(show.showId(), seats.getFirst()))).isFalse();
    }

    /**
     * An ordinary release never touches SOLD seats; only the explicit
     * includeBooked=true (a confirmed booking cancelled and refunded) does.
     */
    @Test
    void bookedSeatsAreReleasedOnlyWhenExplicitlyAsked() {
        ShowCreated show = createShow(TestShows.showWithSeats(2));
        UUID bookingId = UUID.randomUUID();
        List<UUID> seats = TestShows.seatIds(show);
        seatHoldService.hold(show.showId(), seats, bookingId);
        assertThat(seatBookingService.confirm(show.showId(), seats, bookingId)).isTrue();

        // A late ordinary release (e.g. LATE_HOLD_FOR_...) must not undo the sale
        send(Topics.SEATS_RELEASE, bookingId, new SeatsRelease(bookingId, show.showId(), seats, "LATE"));
        // The refund case: the seats go back on sale
        send(Topics.SEATS_RELEASE, bookingId,
                new SeatsRelease(bookingId, show.showId(), seats, "CANCELLED_AFTER_PAYMENT", true));

        SeatsReleased released = read(replies.await(Topics.SEATS_RELEASED, show.showId()), SeatsReleased.class);
        assertThat(released.reason()).isEqualTo("CANCELLED_AFTER_PAYMENT");
        assertThat(showSeatRepository.countByIdShowIdAndStatus(show.showId(), SeatStatus.AVAILABLE)).isEqualTo(2);
        assertThat(redis.hasKey(SeatLockScripts.key(show.showId(), seats.getFirst()))).isFalse();
        // And they can be sold again
        assertThat(seatHoldService.hold(show.showId(), seats, UUID.randomUUID())).isTrue();
    }

    @Test
    void sweeperReleasesExpiredHoldsAndAnnouncesThem() {
        ShowCreated show = createShow(TestShows.showWithSeats(3));
        UUID bookingId = UUID.randomUUID();
        List<UUID> seats = TestShows.seatIds(show).subList(0, 2);
        seatHoldService.hold(show.showId(), seats, bookingId);
        // Pretend 7 minutes passed: move the DB expiry into the past
        jdbcTemplate.update("""
                UPDATE show_seat SET held_until = now() - interval '1 second'
                 WHERE show_id = ? AND status = 'HELD'
                """, show.showId());

        // Run it now instead of waiting for the schedule. (If the scheduled run
        // happens to hold the ShedLock lock right now, this call is skipped and
        // the scheduled run does the work: hence await, not an instant check.)
        sweeper.sweep();

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(showSeatRepository.findByIdShowIdAndIdSeatIdIn(show.showId(), seats))
                        .extracting(ShowSeat::getStatus).containsOnly(SeatStatus.AVAILABLE));
        SeatsReleased released = read(replies.await(Topics.SEATS_RELEASED, show.showId()), SeatsReleased.class);
        assertThat(released.bookingId()).isEqualTo(bookingId);
        assertThat(released.seatIds()).containsExactlyInAnyOrderElementsOf(seats);
        assertThat(released.reason()).isEqualTo("HOLD_EXPIRED");
    }

    // ---- helpers ----

    private ShowCreated createShow(ShowCreated show) {
        showSeatInitializer.createSeats(show);
        return show;
    }

    private void send(String topic, UUID key, Object payload) {
        kafkaTemplate.send(topic, key.toString(), json(topic, key, payload));
    }

    private String json(String topic, UUID key, Object payload) {
        return jsonMapper.writeValueAsString(EventEnvelope.of(topic, key.toString(), payload, Clock.systemUTC()));
    }

    private <T> T read(String json, Class<T> payloadType) {
        return EventEnvelopes.read(jsonMapper, json, payloadType).payload();
    }

    private UUID eventIdOf(String json) {
        return EventEnvelopes.read(jsonMapper, json, Object.class).eventId();
    }
}
