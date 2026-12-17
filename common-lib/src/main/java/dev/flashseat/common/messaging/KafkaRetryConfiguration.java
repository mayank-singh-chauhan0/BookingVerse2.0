package dev.flashseat.common.messaging;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.kafka.annotation.EnableKafkaRetryTopic;
import org.springframework.kafka.config.ContainerCustomizer;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.retrytopic.RetryTopicConfiguration;
import org.springframework.kafka.retrytopic.RetryTopicConfigurationBuilder;
import org.springframework.kafka.retrytopic.SameIntervalTopicReuseStrategy;
import org.springframework.kafka.support.EndpointHandlerMethod;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import tools.jackson.core.JacksonException;

/**
 * What happens when a {@code @KafkaListener} throws: NON-BLOCKING retries.
 *
 * <pre>
 *  seats.held ──fails──► seats.held-booking-service-retry ──(2 s later, 4 attempts in all)──► seats.held-booking-service-dlt
 * </pre>
 *
 * <ul>
 *   <li>The failed message is re-published to the retry topic and the main
 *       topic moves on, so one bad message never blocks its partition (a
 *       "poison pill"), and the healthy messages behind it aren't delayed.</li>
 *   <li>The retry consumer processes it again after a 2 s delay: enough for
 *       a database blip or an optimistic-lock clash to clear.</li>
 *   <li>Still failing after 4 attempts in total: it's parked in the
 *       DEAD-LETTER topic, with the error in its headers. Nothing is lost: it
 *       can be inspected (Kafka UI) and replayed after a fix.</li>
 *   <li>A message that isn't valid JSON will never parse: straight to the DLT.</li>
 * </ul>
 *
 * <p><b>Why the service name is in the topic names</b> (Stage 5): a topic can
 * have several consumer GROUPS, e.g. show.created is read by inventory AND by
 * the waiting room. With a shared {@code show.created-retry}, a message that
 * failed in inventory would also be consumed by the waiting room's retry
 * listener (and the other way round): one service's failures replayed into
 * another service. One retry topic and one DLT per (topic, service) keeps
 * every service's failures to itself.
 *
 * <p>The price of non-blocking retries: a retried message is processed AFTER
 * messages that came behind it, so per-key order is lost for that message.
 * Our consumers cope: the inbox deduplicates, and the saga checks the
 * booking's state before acting.
 *
 * <p>Separate from {@link MessagingConfiguration} because it needs no database:
 * the waiting room (Redis only) imports just this.
 */
@Configuration(proxyBeanMethods = false)
@EnableKafkaRetryTopic
public class KafkaRetryConfiguration {

    private static final Logger log = LoggerFactory.getLogger(KafkaRetryConfiguration.class);

    /**
     * Spring Kafka creates the retry and DLT topics (through KafkaAdmin, so
     * broker auto-creation can stay off) with the same partition count as the
     * main topics: a message is re-published to the SAME partition number.
     */
    @Bean
    RetryTopicConfiguration retryTopicConfiguration(KafkaTemplate<String, String> kafkaTemplate,
                                                    @Value("${spring.application.name}") String serviceName,
                                                    @Value("${flashseat.kafka.replication-factor:1}") short replicationFactor) {
        return RetryTopicConfigurationBuilder.newInstance()
                .fixedBackOff(2_000L)
                .maxAttempts(4)
                // One consumer per retry/DLT topic is plenty. Without this they inherit the main
                // listeners' concurrency (6): dozens of consumers for topics that are normally empty.
                .concurrency(1)
                .sameIntervalTopicReuseStrategy(SameIntervalTopicReuseStrategy.SINGLE_TOPIC)
                .retryTopicSuffix("-" + serviceName + "-retry")
                .dltSuffix("-" + serviceName + "-dlt")
                .notRetryOn(JacksonException.class)
                .autoCreateTopics(true, TopicDeclarations.PARTITIONS, replicationFactor)
                .dltHandlerMethod(new EndpointHandlerMethod(DeadLetterLogger.class, "onDeadLetter"))
                .create(kafkaTemplate);
    }

    /**
     * Kafka listeners run on PLATFORM threads, although
     * {@code spring.threads.virtual.enabled} is on. (Stage 8: booking-service froze.)
     *
     * <p>What happened: with 6 consumers per topic, booking-service has over 50 listener
     * threads. The Kafka client writes log lines while inside {@code synchronized}
     * blocks. On Java 21 through 23, a virtual thread that has to wait there can't leave its
     * carrier thread: it is "pinned". All of them waited for Logback's output lock,
     * all carriers were pinned, and the thread whose turn it was had no carrier
     * left to run on. A deadlock: no listener and no HTTP request moved again.
     *
     * <p>Nothing is lost: virtual threads pay off for thousands of short, mostly
     * waiting tasks. Consumers are a few dozen threads that live as long as the
     * service. (Java 24 removed this kind of pinning, JEP 491.)
     *
     * <p>Spring Boot applies this to every listener container, retry and DLT included.
     */
    @Bean
    ContainerCustomizer<Object, Object, ConcurrentMessageListenerContainer<Object, Object>> platformThreadListeners() {
        return container -> container.getContainerProperties()
                .setListenerTaskExecutor(new SimpleAsyncTaskExecutor("kafka-"));
    }

    @Bean
    DeadLetterLogger deadLetterLogger(ObjectProvider<MeterRegistry> registry) {
        return new DeadLetterLogger(registry.getIfAvailable(SimpleMeterRegistry::new));
    }

    /**
     * Called for each message that lands in a DLT. The message stays in the DLT
     * topic; this makes it loud: an ERROR log line (Loki) and
     * {@code flashseat_kafka_dead_letters_total{topic}} (Prometheus alert
     * "DeadLetters": any dead letter means a bug or bad data that needs a human).
     */
    public static class DeadLetterLogger {

        private final MeterRegistry registry;

        DeadLetterLogger(MeterRegistry registry) {
            this.registry = registry;
        }

        public void onDeadLetter(ConsumerRecord<String, String> record) {
            log.error("Dead letter: {}-{}@{} (key {}). Inspect it in Kafka UI, fix the cause, then replay it.",
                    record.topic(), record.partition(), record.offset(), record.key());
            Counter.builder("flashseat.kafka.dead.letters")
                    .description("Messages that ended in a dead-letter topic")
                    .tag("topic", record.topic())
                    .register(registry)
                    .increment();
        }
    }
}
