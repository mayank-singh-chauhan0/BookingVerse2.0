package dev.flashseat.inventory.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Typed settings from application.yml ({@code flashseat.inventory.*}).
 * Better than scattered {@code @Value} strings: one place, type-checked
 * ("420s" becomes a Duration), easy to pass into unit tests.
 *
 * @param holdTtl            how long a seat stays held while the customer pays
 * @param maxSeatsPerBooking upper limit for one hold request
 */
@ConfigurationProperties("flashseat.inventory")
public record InventoryProperties(Duration holdTtl, int maxSeatsPerBooking) {
}
