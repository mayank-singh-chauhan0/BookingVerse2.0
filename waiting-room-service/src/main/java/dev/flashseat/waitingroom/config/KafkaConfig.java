package dev.flashseat.waitingroom.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaAdmin;

import dev.flashseat.common.event.Topics;
import dev.flashseat.common.messaging.TopicDeclarations;

/**
 * The one topic the waiting room reads. Declared here too (catalog and
 * inventory also declare it): declaring an existing topic is a no-op, and it
 * means the services can start in any order.
 */
@Configuration
public class KafkaConfig {

    @Bean
    KafkaAdmin.NewTopics waitingRoomTopics(@Value("${flashseat.kafka.replication-factor}") int replicationFactor) {
        return TopicDeclarations.of(replicationFactor, Topics.SHOW_CREATED);
    }
}
