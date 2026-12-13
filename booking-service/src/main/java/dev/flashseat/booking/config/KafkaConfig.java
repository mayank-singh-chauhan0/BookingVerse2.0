package dev.flashseat.booking.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaAdmin;

import dev.flashseat.common.event.Topics;
import dev.flashseat.common.messaging.TopicDeclarations;

/** The Kafka topics booking-service reads and writes. */
@Configuration
public class KafkaConfig {

    @Bean
    KafkaAdmin.NewTopics bookingTopics(@Value("${flashseat.kafka.replication-factor}") int replicationFactor) {
        return TopicDeclarations.of(replicationFactor,
                // written: commands to inventory and payment, news for notification
                Topics.BOOKING_CREATED, Topics.BOOKING_CONFIRM, Topics.SEATS_RELEASE, Topics.PAYMENT_REQUESTED,
                Topics.PAYMENT_REFUND_REQUESTED, Topics.BOOKING_CONFIRMED, Topics.BOOKING_CANCELLED,
                // read: the replies
                Topics.SEATS_HELD, Topics.SEATS_HOLD_FAILED, Topics.SEATS_BOOKED, Topics.SEATS_BOOK_FAILED,
                Topics.PAYMENT_SUCCEEDED, Topics.PAYMENT_FAILED, Topics.PAYMENT_REFUNDED);
    }
}
