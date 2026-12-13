package dev.flashseat.common.messaging;

import java.time.Clock;
import java.time.Duration;

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.support.TransactionTemplate;

import dev.flashseat.common.inbox.Inbox;
import dev.flashseat.common.outbox.OutboxRelay;
import dev.flashseat.common.outbox.OutboxTracing;
import dev.flashseat.common.outbox.OutboxWriter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import net.javacrumbs.shedlock.spring.annotation.EnableSchedulerLock;
import tools.jackson.databind.json.JsonMapper;

/**
 * Beans behind {@link EnableFlashSeatMessaging}.
 *
 * <p>{@code @EnableScheduling} turns on {@code @Scheduled} methods (the outbox
 * relay, the sweepers). {@code @EnableSchedulerLock} turns on ShedLock's
 * {@code @SchedulerLock}: with 3 instances of a service running, each
 * scheduled job still runs on only ONE of them at a time.
 *
 * <p>Kafka error handling (retry topics + DLT) lives in
 * {@link KafkaRetryConfiguration}, imported here.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@EnableSchedulerLock(defaultLockAtMostFor = "PT30S")
@Import(KafkaRetryConfiguration.class)
public class MessagingConfiguration {

    /**
     * Trace context through the outbox. The tracer only exists when tracing is
     * on; Spring Boot tests switch tracing off, and then the NOOP versions make
     * this a no-op.
     */
    @Bean
    OutboxTracing outboxTracing(ObjectProvider<Tracer> tracer, ObjectProvider<Propagator> propagator) {
        return new OutboxTracing(tracer.getIfAvailable(() -> Tracer.NOOP),
                propagator.getIfAvailable(() -> Propagator.NOOP));
    }

    @Bean
    OutboxWriter outboxWriter(JdbcTemplate jdbcTemplate, JsonMapper jsonMapper, Clock clock, OutboxTracing tracing) {
        return new OutboxWriter(jdbcTemplate, jsonMapper, clock, tracing);
    }

    @Bean
    OutboxRelay outboxRelay(JdbcTemplate jdbcTemplate, KafkaTemplate<String, String> kafkaTemplate,
                            TransactionTemplate transactionTemplate, Clock clock,
                            @Value("${flashseat.outbox.batch-size:100}") int batchSize,
                            @Value("${flashseat.outbox.retention:P1D}") Duration retention,
                            OutboxTracing tracing) {
        return new OutboxRelay(jdbcTemplate, kafkaTemplate, transactionTemplate, clock, batchSize, retention,
                tracing);
    }

    /**
     * {@code flashseat_outbox_pending}: rows written but not yet confirmed by
     * Kafka. Normally 0–a few (the relay runs every 50 ms). If it keeps growing,
     * Kafka is down or the relay is stuck: events (and with them, bookings)
     * are piling up. That's an alert (infra/docker/prometheus/alerts.yml).
     *
     * <p>A {@link MeterBinder} bean is registered with the meter registry by Spring
     * Boot. The gauge runs its query when Prometheus scrapes (every 15 s), and
     * the partial index on unpublished rows keeps that cheap.
     */
    @Bean
    MeterBinder outboxMetrics(JdbcTemplate jdbcTemplate) {
        return registry -> Gauge.builder("flashseat.outbox.pending",
                        () -> jdbcTemplate.queryForObject(
                                "SELECT count(*) FROM outbox_event WHERE published_at IS NULL", Long.class))
                .description("Outbox rows not yet published to Kafka")
                .register(registry);
    }

    @Bean
    Inbox inbox(JdbcTemplate jdbcTemplate, TransactionTemplate transactionTemplate, Clock clock) {
        return new Inbox(jdbcTemplate, transactionTemplate, clock);
    }

    /**
     * ShedLock stores its locks as rows in the service's own {@code shedlock}
     * table. {@code usingDbTime()}: lock expiry is computed with the DATABASE's
     * clock, so instances whose clocks drift apart still agree on when a lock
     * has expired.
     */
    @Bean
    LockProvider lockProvider(DataSource dataSource) {
        return new JdbcTemplateLockProvider(JdbcTemplateLockProvider.Configuration.builder()
                .withJdbcTemplate(new JdbcTemplate(dataSource))
                .usingDbTime()
                .build());
    }
}
