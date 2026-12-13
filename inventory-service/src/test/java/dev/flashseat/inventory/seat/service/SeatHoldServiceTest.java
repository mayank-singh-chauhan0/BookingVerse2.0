package dev.flashseat.inventory.seat.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import dev.flashseat.common.error.BusinessRuleException;
import dev.flashseat.inventory.config.InventoryProperties;
import dev.flashseat.inventory.redis.SeatLockScripts;
import dev.flashseat.inventory.seat.domain.SeatStatus;
import dev.flashseat.inventory.seat.repository.ShowSeatRepository;
import dev.flashseat.inventory.seat.stream.SeatsChanged;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * Unit test: no Spring, no Docker, runs in milliseconds. Redis and the
 * database are Mockito mocks, so we can force every combination of answers
 * ("Redis yes, DB no", ...) and check SeatHoldService's decisions.
 * The real behaviour of Redis and Postgres is covered by SeatHoldConcurrencyIT.
 */
class SeatHoldServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-09T10:00:00Z");
    private static final Duration TTL = Duration.ofSeconds(420);

    private final SeatLockScripts locks = mock(SeatLockScripts.class);
    private final ShowSeatRepository repository = mock(ShowSeatRepository.class);
    private final TransactionTemplate transactions = new InlineTransactionTemplate();
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry(); // in-memory, readable in asserts
    private final SeatHoldService service = new SeatHoldService(locks, repository, transactions,
            new InventoryProperties(TTL, 6), events, Clock.fixed(NOW, ZoneOffset.UTC), meters);

    private final UUID showId = UUID.randomUUID();
    private final UUID bookingId = UUID.randomUUID();
    private final List<UUID> seats = List.of(UUID.randomUUID(), UUID.randomUUID());

    @Test
    void whenRedisRefusesTheDatabaseIsNeverTouched() {
        given(locks.holdAll(showId, seats, bookingId, TTL)).willReturn(false);

        assertThat(service.hold(showId, seats, bookingId)).isFalse();
        verifyNoInteractions(repository);
        verifyNoInteractions(events);   // nothing changed: nothing to show on the live seat map
        assertThat(attempts("redis_conflict")).isEqualTo(1);
    }

    @Test
    void whenBothAgreeTheHoldSucceedsAndExpiresAfterTheTtl() {
        given(locks.holdAll(showId, seats, bookingId, TTL)).willReturn(true);
        given(repository.holdSeats(showId, seats, bookingId, NOW.plus(TTL), NOW)).willReturn(2);

        assertThat(service.hold(showId, seats, bookingId)).isTrue();
        verify(locks, never()).releaseOwned(any(), anyList(), any());
        verify(events).publishEvent(new SeatsChanged(showId, seats, SeatStatus.HELD));
        assertThat(attempts("held")).isEqualTo(1);
        assertThat(attempts("redis_conflict")).isZero();
    }

    @Test
    void whenTheDatabaseUpdatesFewerRowsBothTheRowsAndTheRedisHoldAreUndone() {
        given(locks.holdAll(showId, seats, bookingId, TTL)).willReturn(true);
        given(repository.holdSeats(eq(showId), eq(seats), eq(bookingId), any(), any())).willReturn(1);

        assertThat(service.hold(showId, seats, bookingId)).isFalse();
        // The one row we DID update is given back by a compensating UPDATE
        // (not by marking the transaction rollback-only: see SeatHoldService)
        verify(repository).releaseSeats(showId, seats, bookingId);
        verify(locks).releaseOwned(showId, seats, bookingId);
        verifyNoInteractions(events);
        assertThat(attempts("db_conflict")).isEqualTo(1);
    }

    private double attempts(String result) {
        return meters.get("flashseat.seat.hold.attempts").tag("result", result).counter().count();
    }

    /** A release that frees only some of the seats can't say which: clients are told to reload. */
    @Test
    void aPartialReleaseAsksTheSeatMapToReload() {
        given(repository.releaseSeats(eq(showId), anyList(), eq(bookingId))).willReturn(1);

        assertThat(service.release(showId, seats, bookingId)).isEqualTo(1);
        ArgumentCaptor<SeatsChanged> change = ArgumentCaptor.forClass(SeatsChanged.class);
        verify(events).publishEvent(change.capture());
        assertThat(change.getValue().status()).isNull();
        assertThat(change.getValue().seatIds()).containsExactlyInAnyOrderElementsOf(seats);
    }

    @Test
    void whenTheDatabaseThrowsTheRedisHoldIsStillUndone() {
        given(locks.holdAll(showId, seats, bookingId, TTL)).willReturn(true);
        given(repository.holdSeats(any(), any(), any(), any(), any())).willThrow(new IllegalStateException("db down"));

        assertThatThrownBy(() -> service.hold(showId, seats, bookingId)).hasMessage("db down");
        verify(locks).releaseOwned(showId, seats, bookingId);
    }

    @Test
    void rejectsMoreSeatsThanAllowed() {
        List<UUID> seven = Collections.nCopies(7, UUID.randomUUID());
        assertThatThrownBy(() -> service.hold(showId, seven, bookingId))
                .isInstanceOf(BusinessRuleException.class)
                .hasMessageContaining("At most 6");
        verifyNoInteractions(locks);
    }

    @Test
    void rejectsTheSameSeatTwice() {
        UUID seat = UUID.randomUUID();
        assertThatThrownBy(() -> service.hold(showId, List.of(seat, seat), bookingId))
                .isInstanceOf(BusinessRuleException.class);
    }

    @Test
    void rejectsAnEmptySelection() {
        assertThatThrownBy(() -> service.hold(showId, List.of(), bookingId))
                .isInstanceOf(BusinessRuleException.class);
    }

    /** Runs the callback directly, without a real database transaction. */
    private static class InlineTransactionTemplate extends TransactionTemplate {
        @Override
        public <T> T execute(TransactionCallback<T> action) {
            return action.doInTransaction(new SimpleTransactionStatus());
        }
    }
}
