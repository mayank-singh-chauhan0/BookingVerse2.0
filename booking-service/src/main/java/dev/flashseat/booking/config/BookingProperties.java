package dev.flashseat.booking.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Typed settings from application.yml ({@code flashseat.booking.*}).
 *
 * @param maxSeatsPerBooking same limit as inventory's; checked here too so a bad
 *                           request gets an immediate 400/422 instead of a failed booking later
 * @param pendingTimeout     a booking still PENDING after this long (inventory never answered)
 *                           is given up on: EXPIRED
 * @param paymentCutoff      payment may only START while at least this much hold time is left.
 *                           Starting a payment 2 seconds before the hold expires would almost
 *                           certainly end in "charged, then refunded", a bad experience
 */
@ConfigurationProperties("flashseat.booking")
public record BookingProperties(int maxSeatsPerBooking, Duration pendingTimeout, Duration paymentCutoff) {
}
