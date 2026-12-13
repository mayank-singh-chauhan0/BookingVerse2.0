package dev.flashseat.payment.bank;

import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;

import dev.flashseat.payment.bank.BankClient.BankCharge;
import dev.flashseat.payment.bank.BankClient.BankRefund;
import dev.flashseat.payment.config.PaymentProperties;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * The bank, behind Resilience4j. Every call goes through:
 *
 * <pre>
 *   Retry( CircuitBreaker( HTTP call with a 2 s timeout ) )
 * </pre>
 *
 * <ul>
 *   <li><b>Retry</b> (outermost): up to 3 attempts, 200 ms then 400 ms apart
 *       (exponential backoff), for "unknown" failures only: 5xx, timeouts,
 *       connection errors. Safe ONLY because every request carries an
 *       idempotency key: a retried charge can't charge twice. A 4xx is never
 *       retried (it would fail again). An open breaker isn't retried either.</li>
 *   <li><b>Circuit breaker</b>: looks at the last 20 calls. If 50% or more
 *       failed, it OPENS: for the next 30 s calls fail immediately
 *       ({@link CallNotPermittedException}) without touching the bank. That
 *       protects us (no threads stuck on a dead bank) and the bank (no retry
 *       storm while it recovers). Then a few test calls go through
 *       (HALF_OPEN); if they work it closes again.</li>
 * </ul>
 *
 * Why is the retry OUTSIDE the breaker? Each attempt is then counted by the
 * breaker, so a struggling bank opens it sooner, and once it's open the
 * remaining retries stop at once.
 *
 * <p>Configured in code rather than with annotations: every setting is
 * visible right here, and the behaviour is unit-tested (ResilientBankTest).
 */
@Component
public class ResilientBank {

    private static final Logger log = LoggerFactory.getLogger(ResilientBank.class);

    private final BankClient client;
    private final Retry retry;
    private final CircuitBreaker circuitBreaker;

    public ResilientBank(BankClient client, PaymentProperties properties, MeterRegistry meters) {
        this.client = client;
        PaymentProperties.Retry retrySettings = properties.bank().retry();
        PaymentProperties.CircuitBreaker breakerSettings = properties.bank().circuitBreaker();

        this.retry = Retry.of("bank", RetryConfig.custom()
                .maxAttempts(retrySettings.maxAttempts())
                .intervalFunction(IntervalFunction.ofExponentialBackoff(retrySettings.initialBackoff(),
                        retrySettings.multiplier()))
                .retryExceptions(BankUnavailableException.class, ResourceAccessException.class)
                .ignoreExceptions(BankRejectedException.class, CallNotPermittedException.class)
                .build());

        this.circuitBreaker = CircuitBreaker.of("bank", CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(breakerSettings.slidingWindowSize())
                .minimumNumberOfCalls(breakerSettings.minimumNumberOfCalls())
                .failureRateThreshold(breakerSettings.failureRateThreshold())
                .waitDurationInOpenState(breakerSettings.waitDurationInOpenState())
                .permittedNumberOfCallsInHalfOpenState(3)
                .recordExceptions(BankUnavailableException.class, ResourceAccessException.class)
                .ignoreExceptions(BankRejectedException.class) // the bank answered: it's healthy
                .build());

        retry.getEventPublisher().onRetry(event -> log.warn("Bank call failed, retry #{} in {}: {}",
                event.getNumberOfRetryAttempts(), event.getWaitInterval(), event.getLastThrowable().toString()));
        circuitBreaker.getEventPublisher().onStateTransition(event ->
                log.warn("Bank circuit breaker: {}", event.getStateTransition()));

        // flashseat.bank.circuit.state{state="closed|open|half_open"}: 1 for the
        // current state, 0 for the others. The alert "BankCircuitOpen" fires on
        // state="open" == 1. A gauge is READ at scrape time, so it always shows
        // the breaker's state right now; nothing to keep in sync.
        for (CircuitBreaker.State state : new CircuitBreaker.State[] {
                CircuitBreaker.State.CLOSED, CircuitBreaker.State.OPEN, CircuitBreaker.State.HALF_OPEN}) {
            Gauge.builder("flashseat.bank.circuit.state", circuitBreaker,
                            breaker -> breaker.getState() == state ? 1 : 0)
                    .description("Bank circuit breaker state (1 = current)")
                    .tag("state", state.name().toLowerCase())
                    .register(meters);
        }
    }

    public BankCharge charge(UUID idempotencyKey, String cardToken, long amountPaise) {
        return call(() -> client.charge(idempotencyKey, cardToken, amountPaise));
    }

    public Optional<BankCharge> findCharge(UUID idempotencyKey) {
        return call(() -> client.findCharge(idempotencyKey));
    }

    public BankRefund refund(UUID idempotencyKey, String chargeId, long amountPaise) {
        return call(() -> client.refund(idempotencyKey, chargeId, amountPaise));
    }

    public CircuitBreaker.State circuitBreakerState() {
        return circuitBreaker.getState();
    }

    private <T> T call(Supplier<T> bankCall) {
        return Retry.decorateSupplier(retry, CircuitBreaker.decorateSupplier(circuitBreaker, bankCall)).get();
    }
}
