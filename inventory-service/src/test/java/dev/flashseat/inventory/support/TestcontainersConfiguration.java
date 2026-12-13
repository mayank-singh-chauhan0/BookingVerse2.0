package dev.flashseat.inventory.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Real infrastructure for integration tests, started in Docker by Testcontainers.
 *
 * <p>Same images as docker-compose.yml, so tests run against the same Postgres,
 * Kafka and Redis versions as the app. An in-memory database (H2) or an
 * embedded fake would not have Postgres's locking behaviour, and that's exactly
 * what the concurrency test is about.
 *
 * <p>{@code @ServiceConnection}: Spring Boot reads each container's random
 * host/port and sets spring.datasource.url, spring.kafka.bootstrap-servers and
 * spring.data.redis.* for us. No manual property wiring.
 *
 * <p>Containers are Spring beans, so they live as long as the Spring test
 * context. Test classes that import this same configuration share one cached
 * context, and therefore one set of containers, which keeps the suite fast.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgres() {
        return new PostgreSQLContainer("postgres:16-alpine");
    }

    @Bean
    @ServiceConnection
    KafkaContainer kafka() {
        return new KafkaContainer("apache/kafka:4.1.0");
    }

    /** No dedicated Redis module needed: name = "redis" tells Boot how to connect to a generic container. */
    @Bean
    @ServiceConnection(name = "redis")
    GenericContainer<?> redis() {
        return new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);
    }
}
