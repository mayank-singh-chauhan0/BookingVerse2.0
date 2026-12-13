package dev.flashseat.waitingroom;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;

import dev.flashseat.common.messaging.KafkaRetryConfiguration;

/**
 * Waiting room: queues users for high-demand shows and admits them at a fixed
 * rate. Redis only, so it imports just the Kafka retry/DLT setup, not
 * {@code @EnableFlashSeatMessaging} (outbox and inbox need a database).
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
@Import(KafkaRetryConfiguration.class)
public class WaitingRoomApplication {

    public static void main(String[] args) {
        SpringApplication.run(WaitingRoomApplication.class, args);
    }
}
