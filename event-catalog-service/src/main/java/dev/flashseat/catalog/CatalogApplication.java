package dev.flashseat.catalog;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import dev.flashseat.common.messaging.EnableFlashSeatMessaging;

/**
 * Event catalog service: venues, seat layouts, events, shows and prices.
 *
 * <p>Read-mostly data that changes rarely. The fast-changing part (which seat
 * is free right now) lives in inventory-service.
 *
 * <p>{@code @EnableFlashSeatMessaging}: transactional outbox + relay for show.created.
 */
@SpringBootApplication
@EnableFlashSeatMessaging
public class CatalogApplication {

    public static void main(String[] args) {
        SpringApplication.run(CatalogApplication.class, args);
    }
}
