package dev.flashseat.common.autoconfigure;

import java.util.Set;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication.Type;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.http.server.reactive.ServerHttpRequest;

import io.micrometer.observation.ObservationPredicate;
import io.micrometer.observation.transport.RequestReplyReceiverContext;

/**
 * Keeps traces about USER work, not housekeeping.
 *
 * <p>Spring observes almost everything: HTTP requests, Kafka sends and receives,
 * Redis commands, {@code @Scheduled} runs. Each observation becomes a span, and
 * an observation with no parent starts a NEW trace. Left alone, Jaeger would
 * be flooded with millions of one-span traces:
 * <ul>
 *   <li>the outbox relay polling every 50 ms, in every service;</li>
 *   <li>the waiting room's ticker and SSE pushes: Redis commands every second;</li>
 *   <li>Prometheus scraping {@code /actuator/prometheus} every 15 s.</li>
 * </ul>
 *
 * <p>The rule, in one sentence: <b>a trace may only START at a real entry point</b>
 * (an HTTP request in or out, a Kafka message, a Kafka send). Anything else
 * is recorded only when it runs INSIDE such a trace. So a Redis command made
 * while handling a booking is a span of that booking's trace, while the same
 * command from the ticker is dropped. Actuator endpoints are never traced.
 *
 * <p>Spring combines all {@link ObservationPredicate} beans with AND: an
 * observation happens only if every predicate says yes. A dropped observation
 * also produces no metrics, which is fine for this noise: nobody needs a latency
 * histogram of the outbox poll.
 */
@AutoConfiguration
@ConditionalOnClass(ObservationPredicate.class)
public class ObservabilityAutoConfiguration {

    /**
     * Observations allowed to start a trace (Spring's observation names).
     *
     * <p>Why is the OUTGOING call {@code http.client.requests} here? Micrometer
     * runs predicates when an observation is CREATED. In blocking code the parent
     * is known by then (the "current" observation of this thread). But the
     * reactive gateway has no thread-local current observation: it creates the
     * client observation first and attaches the parent right after. A
     * "needs a parent" rule would drop it, and with it the traceparent header,
     * breaking every gateway -> service trace. (Found while testing this stage.)
     * Bonus: a bank call from the payment reconciler, outside any request, still
     * gets traced, which is worth it.
     */
    static final Set<String> ENTRY_POINTS = Set.of(
            "http.server.requests",     // a request to a controller / the gateway
            "http.client.requests",     // an outgoing HTTP call (gateway -> service, payment -> bank)
            "spring.kafka.listener",    // a Kafka message arriving
            "spring.kafka.template");   // a Kafka send (e.g. an outbox row written outside any trace)

    @Bean
    ObservationPredicate onlyEntryPointsStartTraces() {
        return (name, context) -> context.getParentObservation() != null || ENTRY_POINTS.contains(name);
    }

    /** Health checks and Prometheus scrapes in the Spring MVC services. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = Type.SERVLET)
    static class ServletActuatorFilter {

        @Bean
        ObservationPredicate noActuatorObservations() {
            return (name, context) -> !(context instanceof ServerRequestObservationContext request
                    && request.getCarrier().getRequestURI().startsWith("/actuator"));
        }
    }

    /** The same for the reactive gateway, whose requests are {@link ServerHttpRequest}s. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = Type.REACTIVE)
    static class ReactiveActuatorFilter {

        @Bean
        ObservationPredicate noActuatorObservations() {
            return (name, context) -> !(context instanceof RequestReplyReceiverContext<?, ?> request
                    && request.getCarrier() instanceof ServerHttpRequest httpRequest
                    && httpRequest.getPath().value().startsWith("/actuator"));
        }
    }
}
