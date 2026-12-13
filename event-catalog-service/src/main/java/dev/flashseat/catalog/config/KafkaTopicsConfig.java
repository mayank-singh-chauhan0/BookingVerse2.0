package dev.flashseat.catalog.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

import dev.flashseat.common.event.Topics;

/**
 * Topics this service writes to.
 *
 * <p>Our Kafka has auto topic creation switched off, so topics must be created
 * on purpose. Spring Boot's {@code KafkaAdmin} creates every {@link NewTopic}
 * bean at startup, and does nothing if the topic already exists. Both the
 * producer (here) and the consumer (inventory) declare it, so whichever
 * service starts first creates it.
 *
 * <p>6 partitions = up to 6 consumer instances can share the work. Messages
 * with the same key (showId) always go to the same partition, so the events
 * for one show are processed in order.
 */
@Configuration
public class KafkaTopicsConfig {

    @Bean
    NewTopic showCreatedTopic(@Value("${flashseat.kafka.replication-factor}") int replicationFactor) {
        return TopicBuilder.name(Topics.SHOW_CREATED).partitions(6).replicas(replicationFactor).build();
    }
}
