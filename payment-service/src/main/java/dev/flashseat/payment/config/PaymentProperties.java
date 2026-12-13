package dev.flashseat.payment.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Typed settings ({@code flashseat.payment.*} in application.yml).
 *
 * @param bank      how to reach the bank, and how hard to try
 * @param reconcile the background job that settles payments whose outcome is unknown
 */
@ConfigurationProperties("flashseat.payment")
public record PaymentProperties(Bank bank, Reconcile reconcile) {

    /**
     * @param readTimeout the "timeout 2 s" of the README: how long ONE bank call may take
     */
    public record Bank(String baseUrl, Duration connectTimeout, Duration readTimeout, Retry retry,
                       CircuitBreaker circuitBreaker) {
    }

    /** Retries of one bank call, a few hundred milliseconds apart: for blips. */
    public record Retry(int maxAttempts, Duration initialBackoff, double multiplier) {
    }

    /**
     * @param failureRateThreshold    percentage of failed calls (in the window) that opens the breaker
     * @param slidingWindowSize       how many of the most recent calls are looked at
     * @param minimumNumberOfCalls    no verdict before this many calls (one failure out of one isn't 100%)
     * @param waitDurationInOpenState how long the breaker stays open before letting test calls through
     */
    public record CircuitBreaker(float failureRateThreshold, int slidingWindowSize, int minimumNumberOfCalls,
                                 Duration waitDurationInOpenState) {
    }

    /**
     * @param lease        a freshly requested payment is left alone by the reconciler for this long,
     *                     so it doesn't race the first attempt (which may take a few seconds)
     * @param retryDelay   wait before trying again after an unknown outcome (grows with each attempt)
     * @param maxRetryDelay upper limit for that wait
     * @param giveUpAfter  if the bank STILL has no charge for a payment this old, it's declared failed
     */
    public record Reconcile(Duration lease, Duration retryDelay, Duration maxRetryDelay, Duration giveUpAfter,
                            int batchSize) {
    }
}
