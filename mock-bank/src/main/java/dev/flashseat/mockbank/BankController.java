package dev.flashseat.mockbank;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import dev.flashseat.mockbank.Bank.Charge;
import dev.flashseat.mockbank.Bank.ChargeStatus;
import dev.flashseat.mockbank.Bank.Refund;

/**
 * The bank's HTTP API, shaped like a typical payment provider's.
 *
 * <pre>
 *  POST /v1/charges                 Idempotency-Key  {cardNumber, amountPaise}  → 200 SUCCEEDED | 402 DECLINED
 *  GET  /v1/charges/by-key/{key}    "what happened to my request?"              → 200 | 404
 *  GET  /v1/charges                 all charges (for demos)
 *  POST /v1/refunds                 Idempotency-Key  {chargeId, amountPaise}     → 200
 * </pre>
 *
 * Errors are deliberately plain JSON ({@code {"error": ..., "message": ...}}):
 * a third party doesn't speak our RFC 7807 dialect.
 */
@RestController
@RequestMapping("/v1")
public class BankController {

    private static final Logger log = LoggerFactory.getLogger(BankController.class);

    public record ChargeRequest(@NotBlank @Size(max = 32) String cardNumber, @Positive long amountPaise) {
    }

    public record RefundRequest(@NotBlank String chargeId, @Positive long amountPaise) {
    }

    /** What clients see of a charge: never the full card number. */
    public record ChargeResponse(String id, ChargeStatus status, long amountPaise, String cardLast4,
                                 String declineCode, Instant createdAt) {

        static ChargeResponse of(Charge charge) {
            return new ChargeResponse(charge.id(), charge.status(), charge.amountPaise(), charge.cardLast4(),
                    charge.declineCode(), charge.createdAt());
        }
    }

    public record RefundResponse(String id, String chargeId, String status, long amountPaise, Instant createdAt) {

        static RefundResponse of(Refund refund) {
            return new RefundResponse(refund.id(), refund.chargeId(), "SUCCEEDED", refund.amountPaise(),
                    refund.createdAt());
        }
    }

    private final Bank bank;
    private final MockBankProperties properties;

    public BankController(Bank bank, MockBankProperties properties) {
        this.bank = bank;
        this.properties = properties;
    }

    @PostMapping("/charges")
    public ResponseEntity<?> charge(@RequestHeader("Idempotency-Key") @Size(max = 100) String idempotencyKey,
                                    @Valid @RequestBody ChargeRequest request) throws InterruptedException {
        String card = request.cardNumber().replace(" ", "");
        if (!card.matches("\\d{16}")) {
            return error(HttpStatus.BAD_REQUEST, "invalid_card", "Card number must have 16 digits");
        }
        TestCard behaviour = TestCard.of(card);

        // An ordinary card may hit a simulated outage: 503 and NOTHING is charged
        if (behaviour == TestCard.APPROVE && ThreadLocalRandom.current().nextDouble() < properties.randomFailureRate()) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "temporarily_unavailable", "Please retry");
        }

        Charge charge = bank.charge(idempotencyKey, card, request.amountPaise());
        log.info("Charge {} (key {}): {} {} paise, card ...{}", charge.id(), idempotencyKey, charge.status(),
                charge.amountPaise(), charge.cardLast4());

        if (behaviour == TestCard.SLOW) {
            // The charge is ALREADY recorded: a client that gives up waiting doesn't undo it
            Thread.sleep(properties.slowCardDelay()); // cheap: Tomcat runs on virtual threads
        }
        if (behaviour == TestCard.LOSE_RESPONSE) {
            // The money is taken, but the client never learns it: the classic payment trap.
            // A client that treats this 500 as "failed" would leave the customer charged with no ticket.
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", "Something went wrong");
        }
        if (charge.status() == ChargeStatus.DECLINED) {
            return ResponseEntity.status(HttpStatus.PAYMENT_REQUIRED).body(ChargeResponse.of(charge));
        }
        return ResponseEntity.ok(ChargeResponse.of(charge));
    }

    /** Lets a client that lost the answer find out what happened to its request. */
    @GetMapping("/charges/by-key/{idempotencyKey}")
    public ResponseEntity<?> chargeByKey(@PathVariable String idempotencyKey) {
        return bank.findChargeByKey(idempotencyKey)
                .<ResponseEntity<?>>map(charge -> ResponseEntity.ok(ChargeResponse.of(charge)))
                .orElseGet(() -> error(HttpStatus.NOT_FOUND, "not_found", "No charge with this key"));
    }

    @GetMapping("/charges")
    public List<Map<String, Object>> charges() {
        return bank.allCharges().stream().map(charge -> Map.<String, Object>of(
                "charge", ChargeResponse.of(charge),
                "refunded", bank.findRefundOfCharge(charge.id()).isPresent())).toList();
    }

    @PostMapping("/refunds")
    public ResponseEntity<?> refund(@RequestHeader("Idempotency-Key") @Size(max = 100) String idempotencyKey,
                                    @Valid @RequestBody RefundRequest request) {
        Refund refund = bank.refund(idempotencyKey, request.chargeId(), request.amountPaise());
        log.info("Refund {} of charge {}: {} paise", refund.id(), refund.chargeId(), refund.amountPaise());
        return ResponseEntity.ok(RefundResponse.of(refund));
    }

    // ---- errors

    @ExceptionHandler(Bank.KeyReuseException.class)
    ResponseEntity<?> keyReuse(Bank.KeyReuseException e) {
        return error(HttpStatus.UNPROCESSABLE_CONTENT, "idempotency_key_reused", e.getMessage());
    }

    @ExceptionHandler(Bank.RefundRefusedException.class)
    ResponseEntity<?> refundRefused(Bank.RefundRefusedException e) {
        return error(HttpStatus.UNPROCESSABLE_CONTENT, "refund_refused", e.getMessage());
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, MissingRequestHeaderException.class})
    ResponseEntity<?> badRequest(Exception e) {
        return error(HttpStatus.BAD_REQUEST, "invalid_request", e.getMessage());
    }

    private static ResponseEntity<Map<String, String>> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(Map.of("error", code, "message", message));
    }
}
