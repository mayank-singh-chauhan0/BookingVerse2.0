package dev.flashseat.booking.domain;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** One status change of a booking: the audit trail (table booking_history). */
@Entity
@Table(name = "booking_history")
public class BookingHistoryEntry {

    /** BIGSERIAL in Postgres: the database numbers the rows. */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(name = "from_status")
    private BookingStatus fromStatus;

    @Enumerated(EnumType.STRING)
    @Column(name = "to_status", nullable = false)
    private BookingStatus toStatus;

    private String reason;

    @Column(nullable = false)
    private Instant at;

    protected BookingHistoryEntry() {
    }

    BookingHistoryEntry(BookingStatus fromStatus, BookingStatus toStatus, String reason, Instant at) {
        this.fromStatus = fromStatus;
        this.toStatus = toStatus;
        this.reason = reason;
        this.at = at;
    }

    public BookingStatus getFromStatus() {
        return fromStatus;
    }

    public BookingStatus getToStatus() {
        return toStatus;
    }

    public String getReason() {
        return reason;
    }

    public Instant getAt() {
        return at;
    }
}
