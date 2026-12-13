package dev.flashseat.inventory.support;

import static org.assertj.core.api.Assertions.fail;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;

/**
 * Test helper: reads what the service under test SENT to Kafka.
 *
 * <p>Uses its own random consumer group reading from the beginning, so it sees
 * every message on the topics, and keeps them all in memory. Tests share
 * topics, so they look messages up by KEY (bookingId or showId), which is
 * unique per test.
 *
 * <p>Not thread-safe (KafkaConsumer isn't): use it from the test thread only.
 */
public class TopicProbe implements AutoCloseable {

    private final KafkaConsumer<String, String> consumer;
    private final List<ConsumerRecord<String, String>> seen = new ArrayList<>();

    public TopicProbe(String bootstrapServers, String... topics) {
        consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers,
                ConsumerConfig.GROUP_ID_CONFIG, "probe-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class));
        consumer.subscribe(List.of(topics));
    }

    /** Waits until a message with this key arrives on this topic and returns its value (the JSON envelope). */
    public String await(String topic, String key, Duration timeout) {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            List<String> found = all(topic, key);
            if (!found.isEmpty()) {
                return found.getFirst();
            }
            consumer.poll(Duration.ofMillis(200)).forEach(seen::add);
        }
        return fail("No message with key %s on %s within %s", key, topic, timeout);
    }

    public String await(String topic, UUID key) {
        return await(topic, key.toString(), Duration.ofSeconds(30));
    }

    /** Reads whatever has arrived during {@code duration}, e.g. to prove that NO more messages come. */
    public void drain(Duration duration) {
        Instant deadline = Instant.now().plus(duration);
        while (Instant.now().isBefore(deadline)) {
            consumer.poll(Duration.ofMillis(200)).forEach(seen::add);
        }
    }

    /** Everything seen so far with this key on this topic. */
    public List<String> all(String topic, String key) {
        return seen.stream()
                .filter(record -> record.topic().equals(topic) && key.equals(record.key()))
                .map(ConsumerRecord::value)
                .toList();
    }

    @Override
    public void close() {
        consumer.close();
    }
}
