package dev.flashseat.booking.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

/**
 * The state machine on its own: plain Java, no Spring, no database.
 */
class BookingTest {

    private static final Instant NOW = Instant.parse("2026-12-09T10:00:00Z");

    private final UUID seat1 = UUID.randomUUID();
    private final UUID seat2 = UUID.randomUUID();
    private final Booking booking = Booking.create(UUID.randomUUID(), "user-1", UUID.randomUUID(),
            List.of(seat1, seat2), NOW);

    @Test
    void happyPathGoesThroughEveryStepAndRecordsIt() {
        booking.seatsHeld(Map.of(seat1, 25_000L, seat2, 40_000L), NOW.plusSeconds(420), NOW);
        assertThat(booking.getTotalPaise()).isEqualTo(65_000L);
        assertThat(booking.getItems()).extracting(BookingItem::pricePaise).containsExactly(25_000L, 40_000L);

        booking.paymentRequested(NOW);
        booking.paymentSucceeded("pay-1", NOW);
        booking.confirmed(NOW);

        assertThat(booking.getStatus()).isEqualTo(BookingStatus.CONFIRMED);
        assertThat(booking.getPaymentId()).isEqualTo("pay-1");
        assertThat(booking.getHistory()).extracting(BookingHistoryEntry::getToStatus).containsExactly(
                BookingStatus.PENDING, BookingStatus.SEATS_HELD, BookingStatus.PAYMENT_PENDING,
                BookingStatus.CONFIRMING, BookingStatus.CONFIRMED);
    }

    @Test
    void cannotPayBeforeTheSeatsAreHeld() {
        assertThatThrownBy(() -> booking.paymentRequested(NOW))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PENDING to PAYMENT_PENDING");
        assertThat(booking.getStatus()).isEqualTo(BookingStatus.PENDING);
        assertThat(booking.getHistory()).hasSize(1); // the refused transition left no trace
    }

    @Test
    void aFinishedBookingCannotBeRevived() {
        booking.cancel("CANCELLED_BY_USER", NOW);

        assertThat(booking.getStatus().isFinal()).isTrue();
        assertThatThrownBy(() -> booking.seatsHeld(Map.of(seat1, 1L, seat2, 1L), NOW, NOW))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> booking.expire("HOLD_EXPIRED", NOW))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aPaidBookingCannotExpireButCanFail() {
        booking.seatsHeld(Map.of(seat1, 1L, seat2, 1L), NOW.plusSeconds(1), NOW);
        booking.paymentRequested(NOW);
        booking.paymentSucceeded("pay-1", NOW);

        // CONFIRMING: the sweeper must never expire a paid booking
        assertThat(BookingStatus.CONFIRMING.canMoveTo(BookingStatus.EXPIRED)).isFalse();
        booking.fail("SEATS_NOT_BOOKABLE", NOW);
        assertThat(booking.getStatus()).isEqualTo(BookingStatus.FAILED);
    }

    @Test
    void holdExpiryIsInclusiveOfTheDeadline() {
        booking.seatsHeld(Map.of(seat1, 1L, seat2, 1L), NOW.plusSeconds(60), NOW);

        assertThat(booking.holdExpired(NOW.plusSeconds(59))).isFalse();
        assertThat(booking.holdExpired(NOW.plusSeconds(60))).isTrue();
    }

    @Test
    void onlyEndedBookingsGiveBackTheirSeats() {
        assertThat(BookingStatus.CANCELLED.endedWithoutTickets()).isTrue();
        assertThat(BookingStatus.EXPIRED.endedWithoutTickets()).isTrue();
        assertThat(BookingStatus.FAILED.endedWithoutTickets()).isTrue();
        assertThat(BookingStatus.REFUNDED.endedWithoutTickets()).isTrue();
        assertThat(BookingStatus.CONFIRMED.endedWithoutTickets()).isFalse();
    }

    @Test
    void aConfirmedBookingCanOnlyBeRefunded() {
        booking.seatsHeld(Map.of(seat1, 1L, seat2, 1L), NOW.plusSeconds(60), NOW);
        booking.paymentRequested(NOW);
        booking.paymentSucceeded("pay-1", NOW);
        booking.confirmed(NOW);

        assertThat(BookingStatus.CONFIRMED.isFinal()).isFalse();
        assertThatThrownBy(() -> booking.cancel("CANCELLED_BY_USER", NOW))
                .isInstanceOf(IllegalStateException.class);

        booking.refundRequested("CANCELLED_BY_USER", NOW);
        booking.refunded("ref-1", NOW);
        assertThat(booking.getStatus()).isEqualTo(BookingStatus.REFUNDED);
        assertThat(booking.getStatus().isFinal()).isTrue();
    }
}
