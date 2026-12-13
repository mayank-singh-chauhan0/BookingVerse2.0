package dev.flashseat.booking;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

import dev.flashseat.common.messaging.EnableFlashSeatMessaging;

/**
 * Booking service: the saga ORCHESTRATOR.
 *
 * <p>It owns the booking and its state machine, sends commands to inventory
 * and payment, and reacts to their replies. It never touches seats or money
 * itself. {@code @EnableFlashSeatMessaging} brings the outbox, inbox, ShedLock
 * and the shared Kafka error handler from common-lib.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableFlashSeatMessaging
public class BookingApplication {

    public static void main(String[] args) {
        SpringApplication.run(BookingApplication.class, args);
    }
}
