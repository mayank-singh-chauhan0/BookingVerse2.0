package dev.flashseat.booking.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.persistence.CascadeType;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import jakarta.persistence.Version;

import dev.flashseat.booking.metrics.BookingMetrics;

/**
 * A booking: the AGGREGATE ROOT of this service. Its seats and its history
 * are only ever changed through it.
 *
 * <p>There are no setters. Every change is a named business method
 * ({@link #seatsHeld}, {@link #cancel}, ...) that goes through
 * {@link #moveTo}, which checks the transition against {@link BookingStatus}
 * and records it in the history. An illegal transition throws: it means a
 * caller forgot to check the status first, which is a bug, not a business case.
 */
@Entity
@Table(name = "booking")
@EntityListeners(BookingMetrics.class) // counts status changes once they're written (Stage 7)
public class Booking {

    @Id
    private UUID id;

    @Column(name = "user_id", nullable = false)
    private String userId;

    @Column(name = "show_id", nullable = false)
    private UUID showId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private BookingStatus status;

    @Column(name = "total_paise")
    private Long totalPaise;

    @Column(name = "hold_expires_at")
    private Instant holdExpiresAt;

    @Column(name = "payment_id")
    private String paymentId;

    @Column(name = "failure_reason")
    private String failureReason;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /**
     * Optimistic locking: the saga (Kafka thread) and the customer (HTTP
     * request) can change the same booking at the same moment, e.g. "cancel"
     * vs "seats.held". The second commit fails instead of silently overwriting.
     *
     * <p>A {@code Long}, not a {@code long}: with our own UUID ids, Spring Data
     * uses "version is null" to know the entity is NEW (then save() does a
     * plain INSERT instead of first SELECTing to merge).
     */
    @Version
    private Long version;

    /** Seats are a value collection: loaded with the booking, max 6 rows. */
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "booking_item", joinColumns = @JoinColumn(name = "booking_id"))
    private List<BookingItem> items = new ArrayList<>();

    /**
     * One-directional: the history rows have a booking_id column, but the
     * entry class doesn't need to know its booking. Saved together with the
     * booking (cascade). {@code updatable = false}: Hibernate writes the
     * booking_id in the INSERT itself instead of a second UPDATE.
     */
    @OneToMany(cascade = CascadeType.ALL)
    @JoinColumn(name = "booking_id", nullable = false, updatable = false)
    @OrderBy("id")
    private List<BookingHistoryEntry> history = new ArrayList<>();

    /**
     * Status changes made in memory that the metrics haven't seen yet. Not a
     * column ({@code @Transient}): {@link BookingMetrics} takes them when
     * Hibernate writes the row. The entity only RECORDS what happened; it knows
     * nothing about Micrometer.
     */
    @Transient
    private List<BookingStatus> uncountedTransitions = new ArrayList<>();

    protected Booking() {
        // for JPA
    }

    public static Booking create(UUID id, String userId, UUID showId, List<UUID> seatIds, Instant now) {
        Booking booking = new Booking();
        booking.id = id;
        booking.userId = userId;
        booking.showId = showId;
        booking.status = BookingStatus.PENDING;
        booking.createdAt = now;
        booking.updatedAt = now;
        seatIds.forEach(seatId -> booking.items.add(new BookingItem(seatId, null)));
        booking.history.add(new BookingHistoryEntry(null, BookingStatus.PENDING, "created", now));
        booking.uncountedTransitions.add(BookingStatus.PENDING);
        return booking;
    }

    // ------------------------------------------------------------------ transitions

    /** Inventory held every seat. Prices and the deadline come from inventory. */
    public void seatsHeld(Map<UUID, Long> pricesBySeat, Instant heldUntil, Instant now) {
        moveTo(BookingStatus.SEATS_HELD, "seats held until " + heldUntil, now);
        items = new ArrayList<>(items.stream()
                .map(item -> new BookingItem(item.seatId(), pricesBySeat.get(item.seatId())))
                .toList());
        totalPaise = pricesBySeat.values().stream().mapToLong(Long::longValue).sum();
        holdExpiresAt = heldUntil;
    }

    public void holdFailed(String reason, Instant now) {
        failureReason = reason;
        moveTo(BookingStatus.FAILED, reason, now);
    }

    public void paymentRequested(Instant now) {
        moveTo(BookingStatus.PAYMENT_PENDING, "payment requested", now);
    }

    /** The money is taken; inventory is now asked to make the seats BOOKED. */
    public void paymentSucceeded(String paymentId, Instant now) {
        this.paymentId = paymentId;
        moveTo(BookingStatus.CONFIRMING, "payment " + paymentId + " succeeded", now);
    }

    public void confirmed(Instant now) {
        moveTo(BookingStatus.CONFIRMED, "seats booked", now);
    }

    public void fail(String reason, Instant now) {
        failureReason = reason;
        moveTo(BookingStatus.FAILED, reason, now);
    }

    public void cancel(String reason, Instant now) {
        failureReason = reason;
        moveTo(BookingStatus.CANCELLED, reason, now);
    }

    /** A confirmed booking is cancelled: the tickets are void, the money is on its way back. */
    public void refundRequested(String reason, Instant now) {
        failureReason = reason;
        moveTo(BookingStatus.REFUND_PENDING, reason, now);
    }

    public void refunded(String refundId, Instant now) {
        moveTo(BookingStatus.REFUNDED, "refund " + refundId + " done", now);
    }

    public void expire(String reason, Instant now) {
        failureReason = reason;
        moveTo(BookingStatus.EXPIRED, reason, now);
    }

    /** Records something that happened without a status change (e.g. a refund of a late payment). */
    public void note(String reason, Instant now) {
        history.add(new BookingHistoryEntry(status, status, reason, now));
        updatedAt = now;
    }

    private void moveTo(BookingStatus next, String reason, Instant now) {
        if (!status.canMoveTo(next)) {
            throw new IllegalStateException("Booking " + id + " cannot go from " + status + " to " + next);
        }
        history.add(new BookingHistoryEntry(status, next, reason, now));
        status = next;
        updatedAt = now;
        uncountedTransitions.add(next);
    }

    /** Hands the not-yet-counted status changes to the caller and forgets them (so each is counted once). */
    public List<BookingStatus> takeUncountedTransitions() {
        List<BookingStatus> taken = List.copyOf(uncountedTransitions);
        uncountedTransitions.clear();
        return taken;
    }

    // ------------------------------------------------------------------ queries

    /** True once the seat hold's deadline has passed (or there is no hold yet). */
    public boolean holdExpired(Instant now) {
        return holdExpiresAt == null || !now.isBefore(holdExpiresAt);
    }

    public boolean isOwnedBy(String someUserId) {
        return userId.equals(someUserId);
    }

    public List<UUID> seatIds() {
        return items.stream().map(BookingItem::seatId).toList();
    }

    public UUID getId() {
        return id;
    }

    public String getUserId() {
        return userId;
    }

    public UUID getShowId() {
        return showId;
    }

    public BookingStatus getStatus() {
        return status;
    }

    public Long getTotalPaise() {
        return totalPaise;
    }

    public Instant getHoldExpiresAt() {
        return holdExpiresAt;
    }

    public String getPaymentId() {
        return paymentId;
    }

    public String getFailureReason() {
        return failureReason;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public List<BookingItem> getItems() {
        return Collections.unmodifiableList(items);
    }

    public List<BookingHistoryEntry> getHistory() {
        return Collections.unmodifiableList(history);
    }
}
