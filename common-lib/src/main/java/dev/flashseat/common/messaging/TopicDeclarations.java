package dev.flashseat.common.messaging;

import java.util.Arrays;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaAdmin;

/**
 * Declares Kafka topics from a service.
 *
 * <p>Auto topic creation is OFF on our broker (a typo in a topic name should
 * fail loudly, not silently create a new topic). So each service declares the
 * topics it reads AND writes, as a {@link KafkaAdmin.NewTopics} bean: on
 * startup Spring's {@code KafkaAdmin} creates the ones that are missing and
 * leaves existing ones alone. Two services declaring the same topic is fine,
 * and the services can start in any order.
 *
 * <p>6 partitions per topic: up to 6 instances of a consumer service can share
 * the work. The partition count can be raised later, but not lowered.
 */
public final class TopicDeclarations {

    public static final int PARTITIONS = 6;

    private TopicDeclarations() {
    }

    public static KafkaAdmin.NewTopics of(int replicationFactor, String... topics) {
        return new KafkaAdmin.NewTopics(Arrays.stream(topics)
                .map(name -> TopicBuilder.name(name).partitions(PARTITIONS).replicas(replicationFactor).build())
                .toArray(NewTopic[]::new));
    }
}
