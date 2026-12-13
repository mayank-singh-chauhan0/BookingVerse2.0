package dev.flashseat.payment.bank;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StreamUtils;
import org.springframework.web.client.RestClient;

import dev.flashseat.payment.config.PaymentProperties;

/**
 * Plain HTTP calls to the bank: no retries, no circuit breaker (that's
 * {@link ResilientBank}'s job). This class only translates HTTP into three
 * kinds of result:
 *
 * <ul>
 *   <li><b>An answer</b> (200, or 402 = declined): we KNOW what happened.</li>
 *   <li>{@link BankRejectedException} (other 4xx): the bank refused our request
 *       itself and did nothing. Retrying the same request can't help.</li>
 *   <li>{@link BankUnavailableException} (5xx), or a timeout / connection error
 *       (Spring's {@code ResourceAccessException}): we DON'T know what happened.
 *       Maybe nothing, maybe the money was taken.</li>
 * </ul>
 *
 * Timeouts: connect 1 s, read 2 s (the README's "timeout 2 s"). Without a
 * read timeout, one hung bank call would hold its thread forever.
 */
@Component
public class BankClient {

    /** What the bank tells us about a charge. status: SUCCEEDED or DECLINED. */
    public record BankCharge(String id, String status, long amountPaise, String cardLast4, String declineCode) {

        public boolean succeeded() {
            return "SUCCEEDED".equals(status);
        }
    }

    public record BankRefund(String id, String chargeId, String status, long amountPaise) {
    }

    private final RestClient restClient;

    /**
     * {@code restClientBuilder} is Spring Boot's builder, not {@code RestClient.builder()}:
     * Boot's comes with the ObservationRegistry (Stage 7), so every bank call
     * is a client span in the payment's trace and carries a traceparent header.
     * A builder made with the static method knows nothing about tracing.
     */
    public BankClient(PaymentProperties properties, RestClient.Builder restClientBuilder) {
        PaymentProperties.Bank bank = properties.bank();
        // HTTP/1.1: the JDK client otherwise tries an HTTP/2 "upgrade" on plain http://,
        // which some servers handle badly (seen as RST_STREAM errors in the tests)
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(bank.connectTimeout())
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(bank.readTimeout());
        this.restClient = restClientBuilder
                .baseUrl(bank.baseUrl())
                .requestFactory(requestFactory)
                .build();
    }

    /**
     * Charges the card. {@code idempotencyKey} = our payment id: calling this
     * again for the same payment can never create a second charge.
     */
    public BankCharge charge(UUID idempotencyKey, String cardToken, long amountPaise) {
        return restClient.post().uri("/v1/charges")
                .header("Idempotency-Key", idempotencyKey.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("cardNumber", cardToken, "amountPaise", amountPaise))
                .exchange((request, response) -> {
                    HttpStatusCode status = response.getStatusCode();
                    if (status.value() == 200 || status.value() == 402) {
                        return response.bodyTo(BankCharge.class);
                    }
                    throw failure("charge", status, body(response.getBody()));
                });
    }

    /** "What happened to my charge request?" Empty = the bank has no charge with this key. */
    public Optional<BankCharge> findCharge(UUID idempotencyKey) {
        return restClient.get().uri("/v1/charges/by-key/{key}", idempotencyKey)
                .exchange((request, response) -> {
                    HttpStatusCode status = response.getStatusCode();
                    if (status.value() == 200) {
                        return Optional.ofNullable(response.bodyTo(BankCharge.class));
                    }
                    if (status.value() == 404) {
                        return Optional.<BankCharge>empty();
                    }
                    throw failure("charge lookup", status, body(response.getBody()));
                });
    }

    /** Full refund of a charge. {@code idempotencyKey} = our refund id. */
    public BankRefund refund(UUID idempotencyKey, String chargeId, long amountPaise) {
        return restClient.post().uri("/v1/refunds")
                .header("Idempotency-Key", idempotencyKey.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("chargeId", chargeId, "amountPaise", amountPaise))
                .exchange((request, response) -> {
                    HttpStatusCode status = response.getStatusCode();
                    if (status.value() == 200) {
                        return response.bodyTo(BankRefund.class);
                    }
                    throw failure("refund", status, body(response.getBody()));
                });
    }

    private static RuntimeException failure(String what, HttpStatusCode status, String body) {
        String message = "Bank " + what + " answered " + status.value() + ": " + body;
        return status.is4xxClientError() ? new BankRejectedException(message) : new BankUnavailableException(message);
    }

    private static String body(InputStream stream) throws IOException {
        return StreamUtils.copyToString(stream, StandardCharsets.UTF_8);
    }
}
