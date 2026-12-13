package dev.flashseat.booking.saga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.kafka.KafkaContainer;

import dev.flashseat.booking.domain.Booking;
import dev.flashseat.booking.domain.BookingHistoryEntry;
import dev.flashseat.booking.domain.BookingStatus;
import dev.flashseat.booking.repository.BookingRepository;
import dev.flashseat.booking.support.TestcontainersConfiguration;
import dev.flashseat.booking.support.TopicProbe;
import dev.flashseat.common.event.EventEnvelope;
import dev.flashseat.common.event.EventEnvelopes;
import dev.flashseat.common.event.SagaEvents.BookingCancelled;
import dev.flashseat.common.event.SagaEvents.BookingConfirm;
import dev.flashseat.common.event.SagaEvents.BookingConfirmed;
import dev.flashseat.common.event.SagaEvents.BookingCreated;
import dev.flashseat.common.event.SagaEvents.HoldFailure;
import dev.flashseat.common.event.SagaEvents.PaymentFailed;
import dev.flashseat.common.event.SagaEvents.PaymentRefunded;
import dev.flashseat.common.event.SagaEvents.PaymentRequested;
import dev.flashseat.common.event.SagaEvents.PaymentSucceeded;
import dev.flashseat.common.event.SagaEvents.RefundRequested;
import dev.flashseat.common.event.SagaEvents.SeatsBookFailed;
import dev.flashseat.common.event.SagaEvents.SeatsBooked;
import dev.flashseat.common.event.SagaEvents.SeatsHeld;
import dev.flashseat.common.event.SagaEvents.SeatsHoldFailed;
import dev.flashseat.common.event.SagaEvents.SeatsRelease;
import dev.flashseat.common.event.Topics;
import dev.flashseat.common.security.KeycloakRealmRoleConverter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import tools.jackson.databind.json.JsonMapper;

/**
 * The whole saga from booking-service's point of view, on real Kafka and Postgres.
 *
 * <p>The test plays the OTHER services: it reads the commands booking-service
 * sends (booking.created, payment.requested, ...) and publishes the replies
 * inventory and payment would send (seats.held, payment.succeeded, ...).
 *
 * <p>Timeouts are shortened (properties below) so expiry can be tested in seconds.
 */
@SpringBootTest(properties = {
        "flashseat.booking.sweep-interval-ms=500",
        "flashseat.booking.payment-cutoff=1s",
        "flashseat.booking.pending-timeout=10s"})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BookingSagaIT {

    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    private static final String REPLAYED = "Idempotent-Replayed";
    private static final String VISA = "4111111111111111";
    /** Retry/DLT topics carry the consuming service's name (see common-lib KafkaRetryConfiguration) */
    private static final String SEATS_HELD_DLT = Topics.SEATS_HELD + "-booking-service-dlt";

    @Autowired
    MockMvc mvc;
    @Autowired
    JsonMapper jsonMapper;
    @Autowired
    KafkaTemplate<String, String> kafkaTemplate;
    @Autowired
    KafkaContainer kafka;
    @Autowired
    BookingRepository bookings;
    @Autowired
    TransactionTemplate transactionTemplate;
    @Autowired
    MeterRegistry meters;

    TopicProbe sent;

    @BeforeAll
    void startProbe() {
        sent = new TopicProbe(kafka.getBootstrapServers(), Topics.BOOKING_CREATED, Topics.PAYMENT_REQUESTED,
                Topics.BOOKING_CONFIRM, Topics.SEATS_RELEASE, Topics.PAYMENT_REFUND_REQUESTED,
                Topics.BOOKING_CONFIRMED, Topics.BOOKING_CANCELLED, SEATS_HELD_DLT);
    }

    @AfterAll
    void stopProbe() {
        sent.close();
    }

    // ------------------------------------------------------------------ happy path

    @Test
    void happyPathFromRequestToConfirmedBooking() throws Exception {
        double confirmedBefore = confirmedCount();
        // find(): null until the first saga finishes (the timer is created on first use)
        Timer sagaTimer = meters.find("flashseat.saga.duration").tag("outcome", "CONFIRMED").timer();
        long sagaTimingsBefore = sagaTimer == null ? 0 : sagaTimer.count();
        UUID showId = UUID.randomUUID();
        List<UUID> seats = List.of(UUID.randomUUID(), UUID.randomUUID());

        // 1. Customer asks for two seats: 202 + PENDING, and inventory is asked to hold them
        UUID bookingId = createBooking(user("alice"), showId, seats);
        BookingCreated holdCommand = payload(sent.await(Topics.BOOKING_CREATED, bookingId), BookingCreated.class);
        assertThat(holdCommand.seatIds()).containsExactlyElementsOf(seats);
        assertThat(holdCommand.userId()).isEqualTo("alice");

        // 2. Inventory: held, with prices
        seatsHeld(bookingId, showId, seats, Instant.now().plusSeconds(420));
        awaitStatus(bookingId, BookingStatus.SEATS_HELD);
        mvc.perform(get("/api/bookings/{id}", bookingId).with(user("alice")))
                .andExpect(jsonPath("$.totalPaise").value(50_000))
                .andExpect(jsonPath("$.seats[0].pricePaise").value(25_000));

        // 3. Customer pays: payment service is asked to charge the total
        mvc.perform(pay(bookingId, user("alice"), UUID.randomUUID(), "4111 1111 1111 1111"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("PAYMENT_PENDING"));
        PaymentRequested charge = payload(sent.await(Topics.PAYMENT_REQUESTED, bookingId), PaymentRequested.class);
        assertThat(charge.amountPaise()).isEqualTo(50_000);
        assertThat(charge.cardToken()).isEqualTo("4111 1111 1111 1111");

        // 4. Payment: succeeded â†’ inventory is asked to make the seats BOOKED
        reply(Topics.PAYMENT_SUCCEEDED, bookingId, new PaymentSucceeded(bookingId, "pay-1", 50_000));
        awaitStatus(bookingId, BookingStatus.CONFIRMING);
        BookingConfirm confirm = payload(sent.await(Topics.BOOKING_CONFIRM, bookingId), BookingConfirm.class);
        assertThat(confirm.seatIds()).containsExactlyElementsOf(seats);

        // 5. Inventory: booked â†’ CONFIRMED, notification is told
        reply(Topics.SEATS_BOOKED, bookingId, new SeatsBooked(bookingId, showId, seats));
        awaitStatus(bookingId, BookingStatus.CONFIRMED);
        BookingConfirmed news = payload(sent.await(Topics.BOOKING_CONFIRMED, bookingId), BookingConfirmed.class);
        assertThat(news.totalPaise()).isEqualTo(50_000);

        assertThat(history(bookingId)).containsExactly(BookingStatus.PENDING, BookingStatus.SEATS_HELD,
                BookingStatus.PAYMENT_PENDING, BookingStatus.CONFIRMING, BookingStatus.CONFIRMED);

        // 6. Metrics (Stage 7): counted by the JPA listener after the commit.
        //    "Greater than", not "+1": other tests may confirm bookings too.
        await().atMost(WAIT).untilAsserted(() -> {
            assertThat(confirmedCount()).isGreaterThan(confirmedBefore);
            assertThat(meters.get("flashseat.saga.duration").tag("outcome", "CONFIRMED").timer().count())
                    .isGreaterThan(sagaTimingsBefore);
        });
    }

    private double confirmedCount() {
        return meters.get("flashseat.booking.status").tag("status", "CONFIRMED").counter().count();
    }

    // ------------------------------------------------------------------ failures and compensation

    @Test
    void holdFailedEndsTheBookingAndTellsTheCustomer() throws Exception {
        UUID showId = UUID.randomUUID();
        UUID bookingId = createBooking(user("bob"), showId, List.of(UUID.randomUUID()));

        reply(Topics.SEATS_HOLD_FAILED, bookingId,
                new SeatsHoldFailed(bookingId, showId, HoldFailure.SEATS_UNAVAILABLE, "taken"));

        awaitStatus(bookingId, BookingStatus.FAILED);
        assertThat(payload(sent.await(Topics.BOOKING_CANCELLED, bookingId), BookingCancelled.class).reason())
                .isEqualTo("FAILED");
        assertThat(bookings.findById(bookingId).orElseThrow().getFailureReason())
                .isEqualTo(HoldFailure.SEATS_UNAVAILABLE);
    }

    @Test
    void failedPaymentReleasesTheSeats() throws Exception {
        UUID showId = UUID.randomUUID();
        List<UUID> seats = List.of(UUID.randomUUID());
        UUID bookingId = heldAndPaying(user("carol"), showId, seats, Instant.now().plusSeconds(420));

        reply(Topics.PAYMENT_FAILED, bookingId, new PaymentFailed(bookingId, "DECLINED"));

        awaitStatus(bookingId, BookingStatus.CANCELLED);
        SeatsRelease release = payload(sent.await(Topics.SEATS_RELEASE, bookingId), SeatsRelease.class);
        assertThat(release.seatIds()).containsExactlyElementsOf(seats);
        assertThat(release.reason()).isEqualTo("PAYMENT_FAILED");
    }

    /**
     * The README's edge case: the hold expires while the payment is in flight,
     * then the payment succeeds anyway. The booking must stay EXPIRED, the
     * seats must be released, and the money must be refunded, exactly ONCE,
     * even though the payment reply is delivered twice.
     */
    @Test
    void paymentArrivingAfterTheHoldExpiredIsRefundedExactlyOnce() throws Exception {
        UUID showId = UUID.randomUUID();
        UUID bookingId = heldAndPaying(user("dave"), showId, List.of(UUID.randomUUID()),
                Instant.now().plusSeconds(3));

        // The sweeper (every 500 ms in this test) gives up once the 3 s hold is over
        awaitStatus(bookingId, BookingStatus.EXPIRED);
        assertThat(payload(sent.await(Topics.SEATS_RELEASE, bookingId), SeatsRelease.class).reason())
                .isEqualTo("EXPIRED");

        // Now the bank finally says yes. Kafka delivers the reply twice (same eventId).
        String lateReply = envelope(Topics.PAYMENT_SUCCEEDED, bookingId,
                new PaymentSucceeded(bookingId, "pay-late", 25_000));
        kafkaTemplate.send(Topics.PAYMENT_SUCCEEDED, bookingId.toString(), lateReply);
        kafkaTemplate.send(Topics.PAYMENT_SUCCEEDED, bookingId.toString(), lateReply);

        RefundRequested refund = payload(sent.await(Topics.PAYMENT_REFUND_REQUESTED, bookingId),
                RefundRequested.class);
        assertThat(refund.paymentId()).isEqualTo("pay-late");
        assertThat(refund.amountPaise()).isEqualTo(25_000);
        assertThat(refund.reason()).isEqualTo("BOOKING_EXPIRED");

        sent.drain(Duration.ofSeconds(3));
        assertThat(sent.all(Topics.PAYMENT_REFUND_REQUESTED, bookingId.toString())).hasSize(1);
        assertThat(bookings.findById(bookingId).orElseThrow().getStatus()).isEqualTo(BookingStatus.EXPIRED);
    }

    @Test
    void paidButSeatsNotBookableIsRefunded() throws Exception {
        UUID showId = UUID.randomUUID();
        List<UUID> seats = List.of(UUID.randomUUID());
        UUID bookingId = heldAndPaying(user("erin"), showId, seats, Instant.now().plusSeconds(420));
        reply(Topics.PAYMENT_SUCCEEDED, bookingId, new PaymentSucceeded(bookingId, "pay-2", 25_000));
        awaitStatus(bookingId, BookingStatus.CONFIRMING);

        reply(Topics.SEATS_BOOK_FAILED, bookingId, new SeatsBookFailed(bookingId, showId, "SEATS_NO_LONGER_HELD"));

        awaitStatus(bookingId, BookingStatus.FAILED);
        RefundRequested refund = payload(sent.await(Topics.PAYMENT_REFUND_REQUESTED, bookingId),
                RefundRequested.class);
        assertThat(refund.paymentId()).isEqualTo("pay-2");
    }

    @Test
    void bookingWithNoAnswerFromInventoryExpires() throws Exception {
        UUID bookingId = createBooking(user("frank"), UUID.randomUUID(), List.of(UUID.randomUUID()));

        // pending-timeout is 10 s in this test
        await().atMost(WAIT).until(() -> statusOf(bookingId) == BookingStatus.EXPIRED);
        assertThat(bookings.findById(bookingId).orElseThrow().getFailureReason())
                .isEqualTo("NO_ANSWER_FROM_INVENTORY");
        sent.await(Topics.SEATS_RELEASE, bookingId);
    }

    // ------------------------------------------------------------------ cancel rules

    @Test
    void customerCanCancelHeldSeatsButNotPayAfterwards() throws Exception {
        UUID showId = UUID.randomUUID();
        List<UUID> seats = List.of(UUID.randomUUID());
        UUID bookingId = createBooking(user("gina"), showId, seats);
        seatsHeld(bookingId, showId, seats, Instant.now().plusSeconds(420));
        awaitStatus(bookingId, BookingStatus.SEATS_HELD);

        mvc.perform(post("/api/bookings/{id}/cancel", bookingId).with(user("gina")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
        sent.await(Topics.SEATS_RELEASE, bookingId);

        // Cancelling again is harmless; paying is refused
        mvc.perform(post("/api/bookings/{id}/cancel", bookingId).with(user("gina")))
                .andExpect(status().isOk());
        mvc.perform(pay(bookingId, user("gina"), UUID.randomUUID(), VISA))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.type").value("https://flashseat.dev/errors/booking-not-payable"));
    }

    @Test
    void cannotCancelOncePaymentHasStarted() throws Exception {
        UUID bookingId = heldAndPaying(user("hank"), UUID.randomUUID(), List.of(UUID.randomUUID()),
                Instant.now().plusSeconds(420));

        mvc.perform(post("/api/bookings/{id}/cancel", bookingId).with(user("hank")))
                .andExpect(status().isConflict());
    }

    /**
     * Cancel while PENDING, then inventory's hold arrives late. The cancel's
     * release might have reached inventory before the hold, so booking must
     * release AGAIN when the late seats.held shows up.
     */
    @Test
    void lateHoldForACancelledBookingIsReleasedAgain() throws Exception {
        UUID showId = UUID.randomUUID();
        List<UUID> seats = List.of(UUID.randomUUID());
        UUID bookingId = createBooking(user("ivy"), showId, seats);
        mvc.perform(post("/api/bookings/{id}/cancel", bookingId).with(user("ivy")))
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        seatsHeld(bookingId, showId, seats, Instant.now().plusSeconds(420));

        await().atMost(WAIT).untilAsserted(() -> {
            sent.drain(Duration.ofMillis(500));
            assertThat(sent.all(Topics.SEATS_RELEASE, bookingId.toString()))
                    .map(json -> payload(json, SeatsRelease.class).reason())
                    .containsExactlyInAnyOrder("CANCELLED", "LATE_HOLD_FOR_CANCELLED");
        });
        assertThat(statusOf(bookingId)).isEqualTo(BookingStatus.CANCELLED);
    }

    // ------------------------------------------------------------------ API rules

    @Test
    void otherUsersCannotSeeABookingButAdminsCan() throws Exception {
        UUID bookingId = createBooking(user("jack"), UUID.randomUUID(), List.of(UUID.randomUUID()));

        mvc.perform(get("/api/bookings/{id}", bookingId).with(user("someone-else")))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/bookings/{id}", bookingId).with(admin()))
                .andExpect(status().isOk());
        mvc.perform(get("/api/bookings/me").with(user("jack")))
                .andExpect(jsonPath("$.items[0].id").value(bookingId.toString()))
                .andExpect(jsonPath("$.totalItems").value(1));
    }

    @Test
    void invalidRequestsAreRejectedBeforeAnythingIsSaved() throws Exception {
        String sevenSeats = jsonMapper.writeValueAsString(Map.of("showId", UUID.randomUUID(),
                "seatIds", List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                        UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())));
        mvc.perform(post("/api/bookings").with(user("kim")).header(IDEMPOTENCY_KEY, UUID.randomUUID()).contentType(MediaType.APPLICATION_JSON).content(sevenSeats))
                .andExpect(status().isUnprocessableContent());

        String noSeats = jsonMapper.writeValueAsString(Map.of("showId", UUID.randomUUID(), "seatIds", List.of()));
        mvc.perform(post("/api/bookings").with(user("kim")).header(IDEMPOTENCY_KEY, UUID.randomUUID()).contentType(MediaType.APPLICATION_JSON).content(noSeats))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/api/bookings").contentType(MediaType.APPLICATION_JSON).content(noSeats))
                .andExpect(status().isUnauthorized());
    }

    // ------------------------------------------------------------------ Stage 4: refunds

    /**
     * Cancelling a CONFIRMED booking: REFUND_PENDING, the BOOKED seats go back
     * on sale (includeBooked=true), payment is asked for exactly one refund
     * even if the customer clicks cancel twice, and payment.refunded ends it
     * as REFUNDED.
     */
    @Test
    void cancellingAConfirmedBookingRefundsItOnce() throws Exception {
        UUID showId = UUID.randomUUID();
        List<UUID> seats = List.of(UUID.randomUUID(), UUID.randomUUID());
        UUID bookingId = confirmed(user("lena"), showId, seats, "pay-lena");

        mvc.perform(post("/api/bookings/{id}/cancel", bookingId).with(user("lena")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REFUND_PENDING"));
        mvc.perform(post("/api/bookings/{id}/cancel", bookingId).with(user("lena")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REFUND_PENDING"));

        SeatsRelease release = payload(sent.await(Topics.SEATS_RELEASE, bookingId), SeatsRelease.class);
        assertThat(release.releasesBookedSeats()).isTrue();
        assertThat(release.seatIds()).containsExactlyElementsOf(seats);
        RefundRequested refund = payload(sent.await(Topics.PAYMENT_REFUND_REQUESTED, bookingId),
                RefundRequested.class);
        assertThat(refund.paymentId()).isEqualTo("pay-lena");
        assertThat(refund.amountPaise()).isEqualTo(50_000);

        // Payment: the money is back
        reply(Topics.PAYMENT_REFUNDED, bookingId, new PaymentRefunded(bookingId, "pay-lena", 50_000, "ref-1"));
        awaitStatus(bookingId, BookingStatus.REFUNDED);
        assertThat(payload(sent.await(Topics.BOOKING_CANCELLED, bookingId), BookingCancelled.class).reason())
                .isEqualTo("REFUNDED");

        sent.drain(Duration.ofSeconds(2));
        assertThat(sent.all(Topics.PAYMENT_REFUND_REQUESTED, bookingId.toString())).hasSize(1);
        assertThat(history(bookingId)).endsWith(BookingStatus.CONFIRMED, BookingStatus.REFUND_PENDING,
                BookingStatus.REFUNDED);
    }

    /** A refund that isn't for a cancelled booking (here: a duplicate charge) only goes into the history. */
    @Test
    void refundOfADuplicateChargeDoesNotChangeTheBooking() throws Exception {
        UUID showId = UUID.randomUUID();
        UUID bookingId = confirmed(user("mia"), showId, List.of(UUID.randomUUID()), "pay-mia");

        reply(Topics.PAYMENT_REFUNDED, bookingId, new PaymentRefunded(bookingId, "pay-other", 25_000, "ref-2"));

        await().atMost(WAIT).untilAsserted(() -> assertThat(historyReasons(bookingId))
                .anyMatch(reason -> reason.contains("pay-other refunded")));
        assertThat(statusOf(bookingId)).isEqualTo(BookingStatus.CONFIRMED);
    }

    // ------------------------------------------------------------------ Stage 4: Idempotency-Key

    @Test
    void retryingACreateWithTheSameKeyReturnsTheFirstBooking() throws Exception {
        String body = jsonMapper.writeValueAsString(Map.of("showId", UUID.randomUUID(),
                "seatIds", List.of(UUID.randomUUID())));
        UUID key = UUID.randomUUID();

        String first = mvc.perform(createRequest(user("nina"), key, body))
                .andExpect(status().isAccepted())
                .andExpect(header().string(REPLAYED, "false"))
                .andReturn().getResponse().getContentAsString();
        String second = mvc.perform(createRequest(user("nina"), key, body))
                .andExpect(status().isAccepted())
                .andExpect(header().string(REPLAYED, "true"))
                .andReturn().getResponse().getContentAsString();

        UUID bookingId = UUID.fromString(jsonMapper.readTree(first).get("id").asString());
        assertThat(jsonMapper.readTree(second).get("id").asString()).isEqualTo(bookingId.toString());
        mvc.perform(get("/api/bookings/me").with(user("nina")))
                .andExpect(jsonPath("$.totalItems").value(1));
        sent.await(Topics.BOOKING_CREATED, bookingId);
    }

    @Test
    void reusingAKeyForADifferentRequestIsRejected() throws Exception {
        UUID key = UUID.randomUUID();
        String body = jsonMapper.writeValueAsString(Map.of("showId", UUID.randomUUID(),
                "seatIds", List.of(UUID.randomUUID())));
        String otherBody = jsonMapper.writeValueAsString(Map.of("showId", UUID.randomUUID(),
                "seatIds", List.of(UUID.randomUUID())));
        mvc.perform(createRequest(user("omar"), key, body)).andExpect(status().isAccepted());

        mvc.perform(createRequest(user("omar"), key, otherBody))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.type").value("https://flashseat.dev/errors/idempotency-key-reused"));
        // Keys are per user: another user may use the same UUID for their own request
        mvc.perform(createRequest(user("pia"), key, otherBody))
                .andExpect(status().isAccepted())
                .andExpect(header().string(REPLAYED, "false"));
    }

    @Test
    void theKeyIsRequired() throws Exception {
        String body = jsonMapper.writeValueAsString(Map.of("showId", UUID.randomUUID(),
                "seatIds", List.of(UUID.randomUUID())));
        mvc.perform(post("/api/bookings").with(user("quinn")).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/bookings").with(user("quinn")).header(IDEMPOTENCY_KEY, "not-a-uuid")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
    }

    /** A double-clicked "Pay" (same key) sends ONE payment request; the second click gets the same answer. */
    @Test
    void payingTwiceWithTheSameKeyRequestsOnePayment() throws Exception {
        UUID showId = UUID.randomUUID();
        List<UUID> seats = List.of(UUID.randomUUID());
        UUID bookingId = createBooking(user("rita"), showId, seats);
        seatsHeld(bookingId, showId, seats, Instant.now().plusSeconds(420));
        awaitStatus(bookingId, BookingStatus.SEATS_HELD);
        UUID key = UUID.randomUUID();

        mvc.perform(pay(bookingId, user("rita"), key, VISA))
                .andExpect(status().isAccepted())
                .andExpect(header().string(REPLAYED, "false"));
        // Without the key this second call would be a 409 (no longer SEATS_HELD)
        mvc.perform(pay(bookingId, user("rita"), key, VISA))
                .andExpect(status().isAccepted())
                .andExpect(header().string(REPLAYED, "true"))
                .andExpect(jsonPath("$.status").value("PAYMENT_PENDING"));

        sent.await(Topics.PAYMENT_REQUESTED, bookingId);
        sent.drain(Duration.ofSeconds(2));
        assertThat(sent.all(Topics.PAYMENT_REQUESTED, bookingId.toString())).hasSize(1);
    }

    /** A failed request doesn't use up its key: after the error, the same key can succeed. */
    @Test
    void aRejectedRequestDoesNotStoreItsKey() throws Exception {
        UUID showId = UUID.randomUUID();
        List<UUID> seats = List.of(UUID.randomUUID());
        UUID bookingId = createBooking(user("sam"), showId, seats);
        UUID key = UUID.randomUUID();

        // Too early: the seats aren't held yet → 409, nothing stored
        mvc.perform(pay(bookingId, user("sam"), key, VISA)).andExpect(status().isConflict());

        seatsHeld(bookingId, showId, seats, Instant.now().plusSeconds(420));
        awaitStatus(bookingId, BookingStatus.SEATS_HELD);
        mvc.perform(pay(bookingId, user("sam"), key, VISA))
                .andExpect(status().isAccepted())
                .andExpect(header().string(REPLAYED, "false"));
    }

    @Test
    void invalidCardTokenIsRejected() throws Exception {
        mvc.perform(pay(UUID.randomUUID(), user("tom"), UUID.randomUUID(), "abc"))
                .andExpect(status().isBadRequest());
    }

    // ------------------------------------------------------------------ Stage 4: dead letters

    /**
     * A message that can never be processed (not even valid JSON) must not
     * block the partition: it goes straight to seats.held-booking-service-dlt (no retries,
     * retrying can't fix bad JSON), and the next message is processed normally.
     */
    @Test
    void poisonMessageGoesToTheDeadLetterTopic() throws Exception {
        UUID showId = UUID.randomUUID();
        List<UUID> seats = List.of(UUID.randomUUID());
        UUID bookingId = createBooking(user("uma"), showId, seats);

        kafkaTemplate.send(Topics.SEATS_HELD, bookingId.toString(), "this is not JSON");
        seatsHeld(bookingId, showId, seats, Instant.now().plusSeconds(420));

        awaitStatus(bookingId, BookingStatus.SEATS_HELD);
        assertThat(sent.await(SEATS_HELD_DLT, bookingId)).isEqualTo("this is not JSON");
    }

    // ------------------------------------------------------------------ helpers

    /** Booking → held → paid → CONFIRMED, playing inventory and payment. */
    private UUID confirmed(RequestPostProcessor who, UUID showId, List<UUID> seats, String paymentId)
            throws Exception {
        UUID bookingId = heldAndPaying(who, showId, seats, Instant.now().plusSeconds(420));
        reply(Topics.PAYMENT_SUCCEEDED, bookingId, new PaymentSucceeded(bookingId, paymentId, 25_000L * seats.size()));
        awaitStatus(bookingId, BookingStatus.CONFIRMING);
        reply(Topics.SEATS_BOOKED, bookingId, new SeatsBooked(bookingId, showId, seats));
        awaitStatus(bookingId, BookingStatus.CONFIRMED);
        return bookingId;
    }

    private static MockHttpServletRequestBuilder createRequest(RequestPostProcessor who, UUID key, String body) {
        return post("/api/bookings").with(who).header(IDEMPOTENCY_KEY, key)
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private MockHttpServletRequestBuilder pay(UUID bookingId, RequestPostProcessor who, UUID key, String card) {
        return post("/api/bookings/{id}/pay", bookingId).with(who).header(IDEMPOTENCY_KEY, key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(Map.of("cardToken", card)));
    }

    private UUID createBooking(RequestPostProcessor who, UUID showId, List<UUID> seats) throws Exception {
        String body = jsonMapper.writeValueAsString(Map.of("showId", showId, "seatIds", seats));
        String response = mvc.perform(post("/api/bookings").with(who).header(IDEMPOTENCY_KEY, UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isAccepted())
                .andExpect(header().exists("Location"))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn().getResponse().getContentAsString();
        return UUID.fromString(jsonMapper.readTree(response).get("id").asString());
    }

    /** Creates a booking, lets "inventory" hold it, and starts payment: PAYMENT_PENDING. */
    private UUID heldAndPaying(RequestPostProcessor who, UUID showId, List<UUID> seats, Instant heldUntil)
            throws Exception {
        UUID bookingId = createBooking(who, showId, seats);
        seatsHeld(bookingId, showId, seats, heldUntil);
        awaitStatus(bookingId, BookingStatus.SEATS_HELD);
        mvc.perform(pay(bookingId, who, UUID.randomUUID(), VISA)).andExpect(status().isAccepted());
        return bookingId;
    }

    /** Plays inventory: every seat costs 25 000 paise. */
    private void seatsHeld(UUID bookingId, UUID showId, List<UUID> seats, Instant heldUntil) {
        reply(Topics.SEATS_HELD, bookingId, new SeatsHeld(bookingId, showId,
                seats.stream().map(seat -> new SeatsHeld.HeldSeat(seat, 25_000)).toList(), heldUntil));
    }

    private void reply(String topic, UUID bookingId, Object payload) {
        kafkaTemplate.send(topic, bookingId.toString(), envelope(topic, bookingId, payload));
    }

    private String envelope(String topic, UUID bookingId, Object payload) {
        return jsonMapper.writeValueAsString(EventEnvelope.of(topic, bookingId.toString(), payload,
                Clock.systemUTC()));
    }

    private <T> T payload(String json, Class<T> type) {
        return EventEnvelopes.read(jsonMapper, json, type).payload();
    }

    private void awaitStatus(UUID bookingId, BookingStatus expected) {
        await().atMost(WAIT).until(() -> statusOf(bookingId) == expected);
    }

    private BookingStatus statusOf(UUID bookingId) {
        return bookings.findById(bookingId).map(Booking::getStatus).orElse(null);
    }

    /** The history is lazy-loaded, so read it inside a transaction. */
    private List<BookingStatus> history(UUID bookingId) {
        return transactionTemplate.execute(tx -> bookings.findById(bookingId).orElseThrow().getHistory().stream()
                .map(BookingHistoryEntry::getToStatus).toList());
    }

    private List<String> historyReasons(UUID bookingId) {
        return transactionTemplate.execute(tx -> bookings.findById(bookingId).orElseThrow().getHistory().stream()
                .map(BookingHistoryEntry::getReason).toList());
    }

    private static RequestPostProcessor user(String sub) {
        return as(sub, "USER");
    }

    private static RequestPostProcessor admin() {
        return as("admin-sub", "USER", "ADMIN");
    }

    /** A JWT shaped like Keycloak's, turned into authorities by OUR converter. */
    private static RequestPostProcessor as(String sub, String... realmRoles) {
        return jwt()
                .jwt(token -> token.subject(sub)
                        .claim("preferred_username", sub)
                        .claim("realm_access", Map.of("roles", List.of(realmRoles))))
                .authorities(new KeycloakRealmRoleConverter());
    }
}
