package dev.flashseat.payment.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaAdmin;

import dev.flashseat.common.event.Topics;
import dev.flashseat.common.messaging.TopicDeclarations;

/** The Kafka topics payment-service reads and writes. */
@Configuration
public class KafkaConfig {

    @Bean
    KafkaAdmin.NewTopics paymentTopics(@Value("${flashseat.kafka.replication-factor}") int replicationFactor) {
        return TopicDeclarations.of(replicationFactor,
                // read
                Topics.PAYMENT_REQUESTED, Topics.PAYMENT_REFUND_REQUESTED,
                // written
                Topics.PAYMENT_SUCCEEDED, Topics.PAYMENT_FAILED, Topics.PAYMENT_REFUNDED);
    }
}
