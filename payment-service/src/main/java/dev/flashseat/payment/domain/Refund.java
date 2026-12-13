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
 * Giving a payment's money back. Full refunds only, at most one per payment
 * (payment_id is UNIQUE). Like Payment, its {@code id} is the bank's
 * idempotency key, so a retried refund can't refund twice.
 *
 * <p>Status: PENDING → SUCCEEDED, or FAILED if the bank refuses outright
 * (needs a human: it should never happen for a charge we know succeeded).
 */
@Entity
@Table(name = "refund")
public class Refund {

    public enum Status { PENDING, SUCCEEDED, FAILED }

    @Id
    private UUID id;

    @Column(name = "payment_id", nullable = false, unique = true)
    private UUID paymentId;

    @Column(name = "amount_paise", nullable = false)
    private long amountPaise;

    @Column(nullable = false)
    private String reason;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Status status;

    @Column(name = "bank_refund_id")
    private String bankRefundId;

    @Column(nullable = false)
    private int attempts;

    @Column(name = "last_error")
    private String lastError;

    @Column(name = "next_attempt_at")
    private Instant nextAttemptAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    private Long version;

    protected Refund() {
    }

    public static Refund request(Payment payment, String reason, Instant firstReconcileAt, Instant now) {
        Refund refund = new Refund();
        refund.id = UUID.randomUUID();
        refund.paymentId = payment.getId();
        refund.amountPaise = payment.getAmountPaise();
        refund.reason = reason;
        refund.status = Status.PENDING;
        refund.nextAttemptAt = firstReconcileAt;
        refund.createdAt = now;
        refund.updatedAt = now;
        return refund;
    }

    public void succeeded(String bankRefundId, Instant now) {
        require();
        this.status = Status.SUCCEEDED;
        this.bankRefundId = bankRefundId;
        this.nextAttemptAt = null;
        this.updatedAt = now;
    }

    public void failed(String error, Instant now) {
        require();
        this.status = Status.FAILED;
        this.lastError = error;
        this.nextAttemptAt = null;
        this.updatedAt = now;
    }

    public void outcomeUnknown(String error, Instant nextAttempt, Instant now) {
        require();
        attempts++;
        lastError = error.length() > 500 ? error.substring(0, 500) : error;
        nextAttemptAt = nextAttempt;
        updatedAt = now;
    }

    private void require() {
        if (status != Status.PENDING) {
            throw new IllegalStateException("Refund " + id + " is already " + status);
        }
    }

    public UUID getId() {
        return id;
    }

    public UUID getPaymentId() {
        return paymentId;
    }

    public long getAmountPaise() {
        return amountPaise;
    }

    public String getReason() {
        return reason;
    }

    public Status getStatus() {
        return status;
    }

    public String getBankRefundId() {
        return bankRefundId;
    }

    public int getAttempts() {
        return attempts;
    }

    public String getLastError() {
        return lastError;
    }
}
