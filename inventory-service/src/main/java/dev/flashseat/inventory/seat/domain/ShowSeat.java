package dev.flashseat.inventory.seat.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

/**
 * One seat of one show, and its current state.
 *
 * <p>Rows are INSERTED with plain JDBC (bulk, idempotent: see
 * ShowSeatInitializer) and state changes are conditional bulk UPDATEs (see
 * ShowSeatRepository). JPA is used to READ them. That's deliberate: the
 * concurrency-critical writes are single SQL statements you can read and
 * reason about, not something Hibernate generates.
 */
@Entity
@Table(name = "show_seat")
public class ShowSeat {

    @EmbeddedId
    private ShowSeatId id;

    @Column(name = "section_id", nullable = false)
    private UUID sectionId;

    @Column(name = "section_name", nullable = false)
    private String sectionName;

    @Column(name = "row_label", nullable = false)
    private String rowLabel;

    @Column(name = "seat_number", nullable = false)
    private int seatNumber;

    @Column(nullable = false)
    private int x;

    @Column(nullable = false)
    private int y;

    @Column(name = "price_paise", nullable = false)
    private long pricePaise;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private SeatStatus status;

    @Column(name = "booking_id")
    private UUID bookingId;

    @Column(name = "held_until")
    private Instant heldUntil;

    /**
     * Optimistic locking. If Hibernate ever updates this row from a loaded
     * entity, it adds "WHERE version = :loadedVersion"; if someone else changed
     * the row in between, 0 rows match and Hibernate throws instead of silently
     * overwriting. Our bulk UPDATEs bump it by hand (version = version + 1) so
     * both paths stay consistent.
     */
    @Version
    @Column(nullable = false)
    private long version;

    protected ShowSeat() {
    }

    /**
     * The status a customer should see right now. A HELD seat whose hold ran
     * out is effectively free again, even before the Stage 3 sweeper resets the
     * row. The hold logic treats it the same way, so display and behaviour agree.
     */
    public SeatStatus effectiveStatus(Instant now) {
        if (status == SeatStatus.HELD && heldUntil != null && heldUntil.isBefore(now)) {
            return SeatStatus.AVAILABLE;
        }
        return status;
    }

    public ShowSeatId getId() {
        return id;
    }

    public UUID getSectionId() {
        return sectionId;
    }

    public String getSectionName() {
        return sectionName;
    }

    public String getRowLabel() {
        return rowLabel;
    }

    public int getSeatNumber() {
        return seatNumber;
    }

    public int getX() {
        return x;
    }

    public int getY() {
        return y;
    }

    public long getPricePaise() {
        return pricePaise;
    }

    public SeatStatus getStatus() {
        return status;
    }

    public UUID getBookingId() {
        return bookingId;
    }

    public Instant getHeldUntil() {
        return heldUntil;
    }

    public long getVersion() {
        return version;
    }
}
