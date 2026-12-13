package dev.flashseat.payment.domain;

/**
 * <pre>
 *  PENDING ──charged──► SUCCEEDED ──refund done──► REFUNDED
 *     └──declined / bank refused / no charge after giving up──► FAILED
 * </pre>
 *
 * PENDING covers both "not tried yet" and "tried, but the outcome is unknown"
 * (timeout, 5xx). In both cases the reconciler will find out. A payment is
 * only ever FAILED when we KNOW no money was taken.
 */
public enum PaymentStatus {
    PENDING, SUCCEEDED, FAILED, REFUNDED
}
