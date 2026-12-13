package dev.flashseat.mockbank;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/**
 * The bank's "database": charges and refunds in memory.
 *
 * <p><b>Idempotency keys, the most important idea here.</b> Every charge and
 * refund request carries an {@code Idempotency-Key} chosen by the CLIENT. The
 * first request with a key creates the charge; any later request with the same
 * key gets the SAME charge back instead of a new one. That's what makes it safe
 * for payment-service to retry after a timeout: "did my charge go through?" no
 * longer matters, because retrying can't charge twice. Real providers (Stripe,
 * Adyen, Razorpay) work the same way.
 *
 * <p>{@code ConcurrentHashMap.computeIfAbsent} is atomic: two requests with
 * the same key at the same moment still create exactly one charge.
 */
@Component
public class Bank {

    public enum ChargeStatus { SUCCEEDED, DECLINED }

    public record Charge(String id, String idempotencyKey, String cardNumber, long amountPaise,
                         ChargeStatus status, String declineCode, Instant createdAt) {

        public String cardLast4() {
            return cardNumber.substring(cardNumber.length() - 4);
        }
    }

    public record Refund(String id, String idempotencyKey, String chargeId, long amountPaise, Instant createdAt) {
    }

    /** The same key was sent again with a different request: a client bug, refused. */
    public static class KeyReuseException extends RuntimeException {
        KeyReuseException(String message) {
            super(message);
        }
    }

    public static class RefundRefusedException extends RuntimeException {
        RefundRefusedException(String message) {
            super(message);
        }
    }

    private final Map<String, Charge> chargesByKey = new ConcurrentHashMap<>();
    private final Map<String, Charge> chargesById = new ConcurrentHashMap<>();
    private final Map<String, Refund> refundsByKey = new ConcurrentHashMap<>();
    private final Map<String, Refund> refundsByCharge = new ConcurrentHashMap<>();
    private final Clock clock;

    public Bank(Clock clock) {
        this.clock = clock;
    }

    /** Creates the charge for this key, or returns the one created earlier with it. */
    public Charge charge(String idempotencyKey, String cardNumber, long amountPaise) {
        Charge charge = chargesByKey.computeIfAbsent(idempotencyKey, key -> {
            boolean declined = TestCard.of(cardNumber) == TestCard.DECLINE;
            Charge created = new Charge("ch_" + UUID.randomUUID(), key, cardNumber, amountPaise,
                    declined ? ChargeStatus.DECLINED : ChargeStatus.SUCCEEDED,
                    declined ? "card_declined" : null, clock.instant());
            chargesById.put(created.id(), created);
            return created;
        });
        if (!charge.cardNumber().equals(cardNumber) || charge.amountPaise() != amountPaise) {
            throw new KeyReuseException("Idempotency-Key " + idempotencyKey + " was already used for a different charge");
        }
        return charge;
    }

    public Optional<Charge> findChargeByKey(String idempotencyKey) {
        return Optional.ofNullable(chargesByKey.get(idempotencyKey));
    }

    public List<Charge> allCharges() {
        return chargesById.values().stream().sorted(Comparator.comparing(Charge::createdAt).reversed()).toList();
    }

    /** Full refunds only, one per charge. Idempotent per key, like charges. */
    public Refund refund(String idempotencyKey, String chargeId, long amountPaise) {
        Refund existing = refundsByKey.get(idempotencyKey);
        if (existing != null) {
            if (!existing.chargeId().equals(chargeId) || existing.amountPaise() != amountPaise) {
                throw new KeyReuseException("Idempotency-Key " + idempotencyKey + " was already used for a different refund");
            }
            return existing;
        }
        Charge charge = chargesById.get(chargeId);
        if (charge == null) {
            throw new RefundRefusedException("No charge " + chargeId);
        }
        if (charge.status() != ChargeStatus.SUCCEEDED) {
            throw new RefundRefusedException("Charge " + chargeId + " was declined: nothing to refund");
        }
        if (amountPaise != charge.amountPaise()) {
            throw new RefundRefusedException("Only full refunds: the charge was " + charge.amountPaise() + " paise");
        }
        Refund refund = refundsByCharge.computeIfAbsent(chargeId, id ->
                new Refund("re_" + UUID.randomUUID(), idempotencyKey, chargeId, amountPaise, clock.instant()));
        if (!refund.idempotencyKey().equals(idempotencyKey)) {
            throw new RefundRefusedException("Charge " + chargeId + " is already refunded");
        }
        refundsByKey.put(idempotencyKey, refund);
        return refund;
    }

    public Optional<Refund> findRefundOfCharge(String chargeId) {
        return Optional.ofNullable(refundsByCharge.get(chargeId));
    }
}
