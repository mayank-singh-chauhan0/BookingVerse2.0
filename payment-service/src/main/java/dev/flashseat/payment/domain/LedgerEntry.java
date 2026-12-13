package dev.flashseat.payment.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * Double-entry bookkeeping, append-only. Every money movement is written as
 * TWO rows of the same amount: a DEBIT on one account and a CREDIT on another.
 *
 * <pre>
 *  charge:  DEBIT  BANK          (money arrived at our bank)
 *           CREDIT TICKET_SALES  (we owe the customer a ticket for it)
 *  refund:  CREDIT BANK          (money left our bank)
 *           DEBIT  TICKET_SALES  (the sale is undone)
 * </pre>
 *
 * Rows are never updated or deleted: a mistake is corrected with a new pair
 * of rows. So the ledger is a full history, and two simple checks catch bugs:
 * debits always equal credits, and the BANK balance must match what the bank
 * itself reports.
 */
@Entity
@Table(name = "ledger_entry")
public class LedgerEntry {

    public enum Account { BANK, TICKET_SALES }

    public enum Direction { DEBIT, CREDIT }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "payment_id", nullable = false)
    private UUID paymentId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Account account;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Direction direction;

    @Column(name = "amount_paise", nullable = false)
    private long amountPaise;

    @Column(nullable = false)
    private String description;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected LedgerEntry() {
    }

    private LedgerEntry(UUID paymentId, Account account, Direction direction, long amountPaise, String description,
                        Instant createdAt) {
        this.paymentId = paymentId;
        this.account = account;
        this.direction = direction;
        this.amountPaise = amountPaise;
        this.description = description;
        this.createdAt = createdAt;
    }

    public static List<LedgerEntry> forCharge(Payment payment, Instant now) {
        String description = "charge " + payment.getBankChargeId() + " for booking " + payment.getBookingId();
        return List.of(
                new LedgerEntry(payment.getId(), Account.BANK, Direction.DEBIT, payment.getAmountPaise(), description, now),
                new LedgerEntry(payment.getId(), Account.TICKET_SALES, Direction.CREDIT, payment.getAmountPaise(), description, now));
    }

    public static List<LedgerEntry> forRefund(Payment payment, Refund refund, Instant now) {
        String description = "refund " + refund.getBankRefundId() + " (" + refund.getReason() + ")";
        return List.of(
                new LedgerEntry(payment.getId(), Account.BANK, Direction.CREDIT, refund.getAmountPaise(), description, now),
                new LedgerEntry(payment.getId(), Account.TICKET_SALES, Direction.DEBIT, refund.getAmountPaise(), description, now));
    }

    public Account getAccount() {
        return account;
    }

    public Direction getDirection() {
        return direction;
    }

    public long getAmountPaise() {
        return amountPaise;
    }
}
