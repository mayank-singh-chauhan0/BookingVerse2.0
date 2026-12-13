package dev.flashseat.waitingroom.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Typed settings from application.yml ({@code flashseat.waiting-room.*}).
 *
 * @param defaultRatePerSecond users admitted per second for a new high-demand show
 *                             (an admin can change it per show)
 * @param admissionTtl         how long an admission (and its token) is valid: time to pick
 *                             seats and start the booking
 * @param admissionSecret      HMAC secret shared with the gateway, which verifies the tokens
 * @param maxCatchUp           after a pause (sale just opened, a slow tick), admit at most
 *                             this much time's worth of users at once, so a backlog doesn't
 *                             turn into a burst
 * @param streamTimeout        how long one SSE connection stays open; the browser reconnects
 *                             by itself afterwards
 */
@ConfigurationProperties("flashseat.waiting-room")
public record WaitingRoomProperties(int defaultRatePerSecond, Duration admissionTtl, String admissionSecret,
                                    Duration maxCatchUp, Duration streamTimeout) {
}
