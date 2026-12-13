package dev.flashseat.common.outbox;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * When does one relay run stop? Each TransactionTemplate.execute() is one batch,
 * so the test only scripts how many rows each batch published. (The batch itself
 * runs against a real Postgres and Kafka in BookingSagaIT.)
 */
class OutboxRelayDrainTest {

    private static final int BATCH_SIZE = 100;
    private static final Instant NOW = Instant.parse("2026-01-01T10:00:00Z");

    private final TransactionTemplate transactions = mock(TransactionTemplate.class);
    private final Clock clock = mock(Clock.class);
    private final OutboxRelay relay =
            new OutboxRelay(null, null, transactions, clock, BATCH_SIZE, Duration.ofDays(1), null);

    @Test
    void keepsGoingWhileBatchesAreFull() {
        when(clock.instant()).thenReturn(NOW);
        when(transactions.execute(any())).thenReturn(100, 100, 37);

        relay.relay();

        verify(transactions, times(3)).execute(any());
    }

    /** 40 of 100 accepted means Kafka refused row 41: wait for the next run instead of spinning. */
    @Test
    void stopsWhenABatchWasNotFullyPublished() {
        when(clock.instant()).thenReturn(NOW);
        when(transactions.execute(any())).thenReturn(40, 100);

        relay.relay();

        verify(transactions, times(1)).execute(any());
    }

    /** With an endless backlog it must hand over long before the 30 s ShedLock lock runs out. */
    @Test
    void stopsAfterItsTimeIsUp() {
        when(clock.instant()).thenReturn(NOW, NOW.plusSeconds(4), NOW.plusSeconds(8), NOW.plusSeconds(12));
        when(transactions.execute(any())).thenReturn(100);

        relay.relay();

        verify(transactions, times(3)).execute(any());
    }
}
