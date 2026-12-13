package dev.flashseat.inventory.seat.domain;

/**
 * <pre>
 *  AVAILABLE --hold--> HELD --confirm (Stage 3)--> BOOKED
 *      ^                 |
 *      +--release/expiry-+
 * </pre>
 */
public enum SeatStatus {
    AVAILABLE, HELD, BOOKED
}
