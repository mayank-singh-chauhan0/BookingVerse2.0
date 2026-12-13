package dev.flashseat.inventory.seat.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import dev.flashseat.common.error.ResourceNotFoundException;
import dev.flashseat.inventory.seat.api.dto.SeatMapResponse;

class SeatMapCacheTest {

    private static final Instant NOW = Instant.parse("2026-01-01T10:00:00Z");

    private final UUID showId = UUID.randomUUID();
    private final SeatMapService service = mock(SeatMapService.class);
    private final Clock clock = mock(Clock.class);
    private final SeatMapCache cache = new SeatMapCache(service, clock, Duration.ofSeconds(1));

    @BeforeEach
    void startClock() {
        when(clock.instant()).thenReturn(NOW);
    }

    @Test
    void answersFromMemoryUntilTheTtlIsOver() {
        when(service.seatMap(showId)).thenReturn(map(2), map(1));

        assertThat(cache.get(showId).available()).isEqualTo(2);
        assertThat(cache.get(showId).available()).isEqualTo(2);
        when(clock.instant()).thenReturn(NOW.plusSeconds(1));
        assertThat(cache.get(showId).available()).isEqualTo(1);

        verify(service, times(2)).seatMap(showId);
    }

    @Test
    void aSeatChangeMakesTheNextRequestLoadAgain() {
        when(service.seatMap(showId)).thenReturn(map(2), map(1));
        cache.get(showId);

        cache.evict(showId);

        assertThat(cache.get(showId).available()).isEqualTo(1);
    }

    /** 1,000 virtual threads at once: one query. Would hang if waiting pinned the carrier threads. */
    @Test
    void aCrowdCausesOneLoad() throws Exception {
        CountDownLatch finishLoading = new CountDownLatch(1);
        when(service.seatMap(showId)).thenAnswer(call -> {
            finishLoading.await();
            return map(7);
        });

        try (ExecutorService users = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<SeatMapResponse>> answers = new ArrayList<>();
            for (int i = 0; i < 1_000; i++) {
                answers.add(users.submit(() -> cache.get(showId)));
            }
            finishLoading.countDown();
            for (Future<SeatMapResponse> answer : answers) {
                assertThat(answer.get(10, TimeUnit.SECONDS).available()).isEqualTo(7);
            }
        }
        verify(service, times(1)).seatMap(showId);
    }

    /** The dangerous race: the query read the OLD state, then the seat changed, then the query finished. */
    @Test
    void aLoadThatWasOvertakenByAChangeIsNotKept() throws Exception {
        CountDownLatch loading = new CountDownLatch(1);
        CountDownLatch finishLoading = new CountDownLatch(1);
        when(service.seatMap(showId)).thenAnswer(call -> {
            loading.countDown();
            finishLoading.await();
            return map(2);          // the old state
        }).thenReturn(map(1));      // the new state

        try (ExecutorService users = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<SeatMapResponse> early = users.submit(() -> cache.get(showId));
            loading.await();
            cache.evict(showId);
            finishLoading.countDown();
            early.get(10, TimeUnit.SECONDS);
        }

        assertThat(cache.get(showId).available()).isEqualTo(1);
    }

    @Test
    void failuresReachTheCallerUnwrappedAndAreNotCached() {
        when(service.seatMap(any())).thenThrow(new ResourceNotFoundException("Show", showId)).thenReturn(map(3));

        assertThatThrownBy(() -> cache.get(showId)).isInstanceOf(ResourceNotFoundException.class);
        assertThat(cache.get(showId).available()).isEqualTo(3);
    }

    @Test
    void expiredEntriesAreRemoved() {
        when(service.seatMap(showId)).thenReturn(map(1));
        cache.get(showId);

        cache.removeExpired();
        assertThat(cache.size()).isEqualTo(1);

        when(clock.instant()).thenReturn(NOW.plusSeconds(2));
        cache.removeExpired();
        assertThat(cache.size()).isZero();
    }

    private SeatMapResponse map(long available) {
        return new SeatMapResponse(showId, available, 0, 0, List.of());
    }
}
