package dev.flashseat.payment.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;

import dev.flashseat.payment.bank.BankClient.BankCharge;
import dev.flashseat.payment.config.PaymentProperties;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * Unit test of the Resilience4j setup: the HTTP client is a Mockito mock,
 * so every failure is forced and counted exactly. Backoffs are 1 ms to keep it fast.
 */
class ResilientBankTest {

    private static final BankCharge OK = new BankCharge("ch_1", "SUCCEEDED", 100, "1111", null);

    private final BankClient client = mock(BankClient.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final ResilientBank bank = new ResilientBank(client, new PaymentProperties(
            new PaymentProperties.Bank("http://unused", Duration.ofSeconds(1), Duration.ofSeconds(2),
                    new PaymentProperties.Retry(3, Duration.ofMillis(1), 2.0),
                    // small window so the breaker's behaviour shows after a few calls
                    new PaymentProperties.CircuitBreaker(50, 6, 6, Duration.ofMinutes(1))),
            null), meters);
    private final UUID key = UUID.randomUUID();

    @Test
    void aBlipIsHiddenByTheRetry() {
        given(client.charge(any(), anyString(), anyLong()))
                .willThrow(new BankUnavailableException("503"))
                .willReturn(OK);

        assertThat(bank.charge(key, "4111", 100)).isEqualTo(OK);
        verify(client, times(2)).charge(key, "4111", 100); // same idempotency key both times
    }

    @Test
    void timeoutsAreRetriedThreeTimesThenReported() {
        given(client.charge(any(), anyString(), anyLong())).willThrow(new ResourceAccessException("read timed out"));

        assertThatThrownBy(() -> bank.charge(key, "4111", 100)).isInstanceOf(ResourceAccessException.class);
        verify(client, times(3)).charge(key, "4111", 100);
    }

    @Test
    void aRefusalIsNeverRetried() {
        given(client.charge(any(), anyString(), anyLong())).willThrow(new BankRejectedException("400"));

        assertThatThrownBy(() -> bank.charge(key, "4111", 100)).isInstanceOf(BankRejectedException.class);
        verify(client, times(1)).charge(key, "4111", 100);
        assertThat(bank.circuitBreakerState()).isEqualTo(CircuitBreaker.State.CLOSED); // the bank is healthy
    }

    @Test
    void aFailingBankOpensTheBreakerAndIsThenLeftAlone() {
        given(client.charge(any(), anyString(), anyLong())).willThrow(new BankUnavailableException("500"));

        // 2 calls × 3 attempts = 6 failures out of 6 → 100% ≥ 50% → OPEN
        assertThatThrownBy(() -> bank.charge(key, "4111", 100)).isInstanceOf(BankUnavailableException.class);
        assertThatThrownBy(() -> bank.charge(key, "4111", 100)).isInstanceOf(BankUnavailableException.class);
        assertThat(bank.circuitBreakerState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(circuitGauge("open")).isEqualTo(1);   // what the BankCircuitOpen alert watches
        assertThat(circuitGauge("closed")).isZero();

        // Fails fast: the bank isn't called at all, and an open breaker isn't retried
        assertThatThrownBy(() -> bank.charge(key, "4111", 100)).isInstanceOf(CallNotPermittedException.class);
        verify(client, times(6)).charge(key, "4111", 100);
        verifyNoMoreInteractions(client);
    }

    private double circuitGauge(String state) {
        return meters.get("flashseat.bank.circuit.state").tag("state", state).gauge().value();
    }
}
