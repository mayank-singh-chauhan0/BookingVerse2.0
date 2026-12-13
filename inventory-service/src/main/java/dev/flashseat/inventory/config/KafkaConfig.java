package dev.flashseat.inventory.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaAdmin;

import dev.flashseat.common.event.Topics;
import dev.flashseat.common.messaging.TopicDeclarations;

/**
 * The Kafka topics inventory reads and writes.
 *
 * <p>The listener error handling (retry topics + DLT) lives in common-lib's
 * {@code KafkaRetryConfiguration}, shared by every service.
 */
@Configuration
public class KafkaConfig {

    @Bean
    KafkaAdmin.NewTopics inventoryTopics(@Value("${flashseat.kafka.replication-factor}") int replicationFactor) {
        return TopicDeclarations.of(replicationFactor,
                // read
                Topics.SHOW_CREATED, Topics.BOOKING_CREATED, Topics.BOOKING_CONFIRM, Topics.SEATS_RELEASE,
                // written
                Topics.SEATS_HELD, Topics.SEATS_HOLD_FAILED, Topics.SEATS_BOOKED, Topics.SEATS_BOOK_FAILED,
                Topics.SEATS_RELEASED);
    }
}
