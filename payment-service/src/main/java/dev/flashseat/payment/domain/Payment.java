package dev.flashseat.payment.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

/**
 * One payment for one booking (booking_id is UNIQUE: a booking can never be
 * charged through two payments).
 *
 * <p>The payment's {@code id} is also the bank's idempotency key for the
 * charge. Every attempt for this payment, however many times we retry,
 * sends the same key, so the bank creates at most ONE charge.
 */
@Entity
@Table(name = "payment")
public class Payment {

    @Id
    private UUID id;

    @Column(name = "booking_id", nullable = false, unique = true)
    private UUID bookingId;

    @Column(name = "user_id", nullable = false)
    private String userId;

    @Column(name = "amount_paise", nullable = false)
    private long amountPaise;

    /**
     * Kept so the reconciler can retry the charge. With a real provider this is
     * an opaque token (never a card number); with the mock bank it's a test card.
     */
    @Column(name = "card_token", nullable = false)
    private String cardToken;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private PaymentStatus status;

    @Column(name = "bank_charge_id")
    private String bankChargeId;

    @Column(name = "failure_reason")
    private String failureReason;

    /** How many attempts ended with an UNKNOWN outcome. */
    @Column(nullable = false)
    private int attempts;

    @Column(name = "last_error")
    private String lastError;

    /** When the reconciler may look at this payment next (only while PENDING). */
    @Column(name = "next_attempt_at")
    private Instant nextAttemptAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /** Optimistic locking: the first attempt and the reconciler can never both record an outcome. */
    @Version
    private Long version;

    protected Payment() {
    }

    public static Payment request(UUID bookingId, String userId, long amountPaise, String cardToken,
                                  Instant firstReconcileAt, Instant now) {
        Payment payment = new Payment();
        payment.id = UUID.randomUUID();
        payment.bookingId = bookingId;
        payment.userId = userId;
        payment.amountPaise = amountPaise;
        payment.cardToken = cardToken.replace(" ", "");
        payment.status = PaymentStatus.PENDING;
        payment.nextAttemptAt = firstReconcileAt;
        payment.createdAt = now;
        payment.updatedAt = now;
        return payment;
    }

    public void succeeded(String chargeId, Instant now) {
        require(PaymentStatus.PENDING);
        status = PaymentStatus.SUCCEEDED;
        bankChargeId = chargeId;
        nextAttemptAt = null;
        updatedAt = now;
    }

    public void failed(String reason, Instant now) {
        require(PaymentStatus.PENDING);
        status = PaymentStatus.FAILED;
        failureReason = reason;
        nextAttemptAt = null;
        updatedAt = now;
    }

    /** The bank call ended without a known outcome: stay PENDING, look again later. */
    public void outcomeUnknown(String error, Instant nextAttempt, Instant now) {
        require(PaymentStatus.PENDING);
        attempts++;
        lastError = error.length() > 500 ? error.substring(0, 500) : error;
        nextAttemptAt = nextAttempt;
        updatedAt = now;
    }

    public void refunded(Instant now) {
        require(PaymentStatus.SUCCEEDED);
        status = PaymentStatus.REFUNDED;
        updatedAt = now;
    }

    private void require(PaymentStatus expected) {
        if (status != expected) {
            throw new IllegalStateException("Payment " + id + " is " + status + ", expected " + expected);
        }
    }

    public String cardLast4() {
        return cardToken.substring(Math.max(0, cardToken.length() - 4));
    }

    public UUID getId() {
        return id;
    }

    public UUID getBookingId() {
        return bookingId;
    }

    public String getUserId() {
        return userId;
    }

    public long getAmountPaise() {
        return amountPaise;
    }

    public String getCardToken() {
        return cardToken;
    }

    public PaymentStatus getStatus() {
        return status;
    }

    public String getBankChargeId() {
        return bankChargeId;
    }

    public String getFailureReason() {
        return failureReason;
    }

    public int getAttempts() {
        return attempts;
    }

    public String getLastError() {
        return lastError;
    }

    public Instant getNextAttemptAt() {
        return nextAttemptAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
