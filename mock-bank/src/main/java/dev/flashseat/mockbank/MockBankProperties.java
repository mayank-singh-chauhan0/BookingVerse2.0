package dev.flashseat.mockbank;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param slowCardDelay     how long the "slow" test card makes every charge request wait
 * @param randomFailureRate share (0.0 to 1.0) of ordinary charges answered with
 *                          503 "temporarily unavailable" WITHOUT charging. 0 by default;
 *                          the Stage 8 load tests raise it to exercise retries and
 *                          the circuit breaker
 */
@ConfigurationProperties("mock-bank")
public record MockBankProperties(Duration slowCardDelay, double randomFailureRate) {
}
