package dev.flashseat.inventory;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

import dev.flashseat.common.messaging.EnableFlashSeatMessaging;

/**
 * Inventory service: seat availability per show, seat holds, and the final
 * booking or release of seats, driven by the booking saga.
 *
 * <p>{@code @ConfigurationPropertiesScan} finds {@code @ConfigurationProperties}
 * records such as {@link dev.flashseat.inventory.config.InventoryProperties}.
 * {@code @EnableFlashSeatMessaging}: outbox (writer + relay), inbox, ShedLock
 * and the shared Kafka error handler, from common-lib.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableFlashSeatMessaging
public class InventoryApplication {

    public static void main(String[] args) {
        SpringApplication.run(InventoryApplication.class, args);
    }
}
