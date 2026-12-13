package dev.flashseat.payment;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.MappingBuilder;

import dev.flashseat.common.event.EventEnvelope;
import dev.flashseat.common.event.EventEnvelopes;
import dev.flashseat.common.event.SagaEvents.PaymentFailed;
import dev.flashseat.common.event.SagaEvents.PaymentRefunded;
import dev.flashseat.common.event.SagaEvents.PaymentRequested;
import dev.flashseat.common.event.SagaEvents.PaymentSucceeded;
import dev.flashseat.common.event.SagaEvents.RefundRequested;
import dev.flashseat.common.event.Topics;
import dev.flashseat.payment.domain.LedgerEntry;
import dev.flashseat.payment.domain.Payment;
import dev.flashseat.payment.domain.PaymentStatus;
import dev.flashseat.payment.repository.LedgerEntryRepository;
import dev.flashseat.payment.repository.PaymentRepository;
import dev.flashseat.payment.repository.RefundRepository;
import dev.flashseat.payment.support.TestcontainersConfiguration;
import dev.flashseat.payment.support.TopicProbe;
import tools.jackson.databind.json.JsonMapper;

/**
 * payment-service end to end: real Kafka and Postgres, and WireMock playing
 * the bank. WireMock can do what a real bank does on a bad day: answer
 * slowly, answer 500 after taking the money, be down for a while.
 *
 * <p>The test plays booking-service: it sends payment.requested /
 * payment.refund-requested and reads payment.succeeded / failed / refunded.
 *
 * <p>The reconcile lease keeps its production value (30 s): it reserves a new
 * payment for its first attempt. With a short lease, a slow machine lets the
 * reconciler finish the payment while the first attempt is still retrying.
 *
 * <p>Timeouts are shortened (read timeout 500 ms, reconcile every 300 ms) and
 * the circuit breaker is effectively off here: its behaviour is covered by
 * ResilientBankTest, and an open breaker would make these tests depend on
 * each other.
 */
@SpringBootTest(properties = {
        "flashseat.payment.bank.read-timeout=500ms",
        "flashseat.payment.bank.retry.initial-backoff=50ms",
        "flashseat.payment.bank.circuit-breaker.minimum-number-of-calls=1000",
        "flashseat.payment.bank.circuit-breaker.sliding-window-size=1000",
        "flashseat.payment.reconcile.interval-ms=300",
        "flashseat.payment.reconcile.lease=30s",
        "flashseat.payment.reconcile.retry-delay=300ms"})
@Import(TestcontainersConfiguration.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PaymentFlowIT {

    private static final String APPROVE = "4111111111111111";
    private static final String DECLINE = "4000000000000002";
    private static final String SLOW = "4000000000000119";
    private static final String LOST = "4000000000000341";

    static final WireMockServer BANK = new WireMockServer(options().dynamicPort());

    static {
        BANK.start();
    }

    @DynamicPropertySource
    static void bankUrl(DynamicPropertyRegistry registry) {
        registry.add("flashseat.payment.bank.base-url", BANK::baseUrl);
    }

    @Autowired
    KafkaTemplate<String, String> kafkaTemplate;
    @Autowired
    KafkaContainer kafka;
    @Autowired
    JsonMapper jsonMapper;
    @Autowired
    PaymentRepository payments;
    @Autowired
    RefundRepository refunds;
    @Autowired
    LedgerEntryRepository ledger;

    TopicProbe replies;

    @BeforeAll
    void startProbe() {
        replies = new TopicProbe(kafka.getBootstrapServers(), Topics.PAYMENT_SUCCEEDED, Topics.PAYMENT_FAILED,
                Topics.PAYMENT_REFUNDED);
    }

    @AfterAll
    void stop() {
        replies.close();
        BANK.stop();
    }

    @BeforeEach
    void resetBank() {
        BANK.resetAll();
    }

    @Test
    void successfulChargeIsReportedAndBooked() {
        BANK.stubFor(chargeFor(APPROVE).willReturn(okJson(charge("ch_ok", "SUCCEEDED", 50_000))));
        UUID bookingId = requestPayment(50_000, APPROVE);

        PaymentSucceeded succeeded = payload(replies.await(Topics.PAYMENT_SUCCEEDED, bookingId), PaymentSucceeded.class);
        assertThat(succeeded.amountPaise()).isEqualTo(50_000);

        Payment payment = payments.findByBookingId(bookingId).orElseThrow();
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(payment.getBankChargeId()).isEqualTo("ch_ok");
        assertThat(succeeded.paymentId()).isEqualTo(payment.getId().toString());
        // The bank got our payment id as the idempotency key
        BANK.verify(1, postRequestedFor(urlPathEqualTo("/v1/charges"))
                .withHeader("Idempotency-Key", equalTo(payment.getId().toString())));
        // Double entry: money in the bank, owed as ticket sales
        assertThat(ledger.findByPaymentIdOrderById(payment.getId()))
                .extracting(LedgerEntry::getAccount, LedgerEntry::getDirection)
                .containsExactly(
                        tuple(LedgerEntry.Account.BANK, LedgerEntry.Direction.DEBIT),
                        tuple(LedgerEntry.Account.TICKET_SALES, LedgerEntry.Direction.CREDIT));
    }

    @Test
    void declinedCardIsReportedAsFailed() {
        BANK.stubFor(chargeFor(DECLINE).willReturn(aResponse().withStatus(402)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"id\":\"ch_no\",\"status\":\"DECLINED\",\"amountPaise\":100,\"declineCode\":\"card_declined\"}")));
        UUID bookingId = requestPayment(100, DECLINE);

        PaymentFailed failed = payload(replies.await(Topics.PAYMENT_FAILED, bookingId), PaymentFailed.class);
        assertThat(failed.reason()).isEqualTo("CARD_DECLINED");
        BANK.verify(1, postRequestedFor(urlPathEqualTo("/v1/charges"))); // a decline is an answer: no retry
    }

    /**
     * THE payment trap: the bank takes the money and the answer is lost (500).
     * We must not report "failed". The payment stays PENDING, the reconciler
     * asks the bank, finds the charge, and reports success.
     */
    @Test
    void lostResponseIsReconciledIntoASuccessNotAFailure() {
        BANK.stubFor(chargeFor(LOST).willReturn(aResponse().withStatus(500)));
        BANK.stubFor(get(urlPathMatching("/v1/charges/by-key/.*"))
                .willReturn(okJson(charge("ch_lost", "SUCCEEDED", 7_000))));
        UUID bookingId = requestPayment(7_000, LOST);

        replies.await(Topics.PAYMENT_SUCCEEDED, bookingId);
        Payment payment = payments.findByBookingId(bookingId).orElseThrow();
        assertThat(payment.getBankChargeId()).isEqualTo("ch_lost");
        assertThat(payment.getAttempts()).isGreaterThanOrEqualTo(1);
        // 3 POSTs (1 + 2 retries), all with the SAME idempotency key: at most one charge
        BANK.verify(3, postRequestedFor(urlPathEqualTo("/v1/charges"))
                .withHeader("Idempotency-Key", equalTo(payment.getId().toString())));
        assertThat(replies.all(Topics.PAYMENT_FAILED, bookingId.toString())).isEmpty();
    }

    /** A slow bank (longer than our 500 ms read timeout here) is an UNKNOWN outcome too. */
    @Test
    void timeoutIsReconciledLikeALostResponse() {
        BANK.stubFor(chargeFor(SLOW).willReturn(okJson(charge("ch_slow", "SUCCEEDED", 3_000)).withFixedDelay(1_500)));
        BANK.stubFor(get(urlPathMatching("/v1/charges/by-key/.*"))
                .willReturn(okJson(charge("ch_slow", "SUCCEEDED", 3_000))));
        UUID bookingId = requestPayment(3_000, SLOW);

        replies.await(Topics.PAYMENT_SUCCEEDED, bookingId);
        Payment payment = payments.findByBookingId(bookingId).orElseThrow();
        // The first attempt gave up waiting (the read timeout cancels the request): outcome unknown
        assertThat(payment.getAttempts()).isGreaterThanOrEqualTo(1);
        assertThat(payment.getLastError()).contains("ResourceAccessException");
        assertThat(payment.getBankChargeId()).isEqualTo("ch_slow");
    }

    @Test
    void aBookingIsChargedOnceEvenIfAskedThreeTimes() {
        BANK.stubFor(chargeFor(APPROVE).willReturn(okJson(charge("ch_once", "SUCCEEDED", 900))));
        UUID bookingId = UUID.randomUUID();
        String message = envelope(Topics.PAYMENT_REQUESTED, bookingId,
                new PaymentRequested(bookingId, "user-1", 900, APPROVE));

        kafkaTemplate.send(Topics.PAYMENT_REQUESTED, bookingId.toString(), message);  // the original
        kafkaTemplate.send(Topics.PAYMENT_REQUESTED, bookingId.toString(), message);  // redelivered (same eventId)
        kafkaTemplate.send(Topics.PAYMENT_REQUESTED, bookingId.toString(),           // a new event, same booking
                envelope(Topics.PAYMENT_REQUESTED, bookingId, new PaymentRequested(bookingId, "user-1", 900, APPROVE)));

        replies.await(Topics.PAYMENT_SUCCEEDED, bookingId);
        replies.drain(Duration.ofSeconds(3));
        assertThat(replies.all(Topics.PAYMENT_SUCCEEDED, bookingId.toString())).hasSize(1);
        BANK.verify(1, postRequestedFor(urlPathEqualTo("/v1/charges")));
    }

    @Test
    void refundGivesTheMoneyBackAndBalancesTheLedger() {
        UUID bookingId = paidBooking(25_000, "ch_ref");
        BANK.stubFor(post(urlPathEqualTo("/v1/refunds"))
                .withRequestBody(matchingJsonPath("$.chargeId", equalTo("ch_ref")))
                .willReturn(okJson("{\"id\":\"re_1\",\"chargeId\":\"ch_ref\",\"status\":\"SUCCEEDED\",\"amountPaise\":25000}")));

        requestRefund(bookingId);

        PaymentRefunded refunded = payload(replies.await(Topics.PAYMENT_REFUNDED, bookingId), PaymentRefunded.class);
        assertThat(refunded.amountPaise()).isEqualTo(25_000);
        Payment payment = payments.findByBookingId(bookingId).orElseThrow();
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
        // Charge + refund: every account nets to zero
        assertThat(balance(payment.getId(), LedgerEntry.Account.BANK)).isZero();
        assertThat(balance(payment.getId(), LedgerEntry.Account.TICKET_SALES)).isZero();
        assertThat(ledger.findByPaymentIdOrderById(payment.getId())).hasSize(4);
    }

    @Test
    void refundIsRetriedUntilTheBankIsBack() {
        UUID bookingId = paidBooking(4_000, "ch_down");
        BANK.stubFor(post(urlPathEqualTo("/v1/refunds")).willReturn(aResponse().withStatus(503)));

        requestRefund(bookingId);
        UUID paymentId = payments.findByBookingId(bookingId).orElseThrow().getId();
        await().atMost(Duration.ofSeconds(30)).until(() ->
                refunds.findByPaymentId(paymentId).map(r -> r.getAttempts() >= 2).orElse(false));

        // The bank recovers
        BANK.stubFor(post(urlPathEqualTo("/v1/refunds"))
                .willReturn(okJson("{\"id\":\"re_2\",\"chargeId\":\"ch_down\",\"status\":\"SUCCEEDED\",\"amountPaise\":4000}")));
        replies.await(Topics.PAYMENT_REFUNDED, bookingId);
        assertThat(payments.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.REFUNDED);
    }

    // ---- helpers

    private UUID paidBooking(long amount, String chargeId) {
        BANK.stubFor(chargeFor(APPROVE).willReturn(okJson(charge(chargeId, "SUCCEEDED", amount))));
        UUID bookingId = requestPayment(amount, APPROVE);
        replies.await(Topics.PAYMENT_SUCCEEDED, bookingId);
        return bookingId;
    }

    private UUID requestPayment(long amount, String card) {
        UUID bookingId = UUID.randomUUID();
        send(Topics.PAYMENT_REQUESTED, bookingId, new PaymentRequested(bookingId, "user-1", amount, card));
        return bookingId;
    }

    private void requestRefund(UUID bookingId) {
        Payment payment = payments.findByBookingId(bookingId).orElseThrow();
        send(Topics.PAYMENT_REFUND_REQUESTED, bookingId, new RefundRequested(bookingId, payment.getId().toString(),
                payment.getAmountPaise(), "CANCELLED_BY_USER"));
    }

    private long balance(UUID paymentId, LedgerEntry.Account account) {
        List<LedgerEntry> entries = ledger.findByPaymentIdOrderById(paymentId);
        return entries.stream().filter(e -> e.getAccount() == account)
                .mapToLong(e -> e.getDirection() == LedgerEntry.Direction.DEBIT ? e.getAmountPaise() : -e.getAmountPaise())
                .sum();
    }

    private static MappingBuilder chargeFor(String card) {
        return post(urlPathEqualTo("/v1/charges")).withRequestBody(matchingJsonPath("$.cardNumber", equalTo(card)));
    }

    private static String charge(String id, String status, long amount) {
        return "{\"id\":\"" + id + "\",\"status\":\"" + status + "\",\"amountPaise\":" + amount + ",\"cardLast4\":\"0000\"}";
    }

    private void send(String topic, UUID bookingId, Object payload) {
        kafkaTemplate.send(topic, bookingId.toString(), envelope(topic, bookingId, payload));
    }

    private String envelope(String topic, UUID bookingId, Object payload) {
        return jsonMapper.writeValueAsString(EventEnvelope.of(topic, bookingId.toString(), payload, Clock.systemUTC()));
    }

    private <T> T payload(String json, Class<T> type) {
        return EventEnvelopes.read(jsonMapper, json, type).payload();
    }
}
