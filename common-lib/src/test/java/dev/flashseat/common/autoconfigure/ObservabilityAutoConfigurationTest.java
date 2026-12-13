package dev.flashseat.common.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationPredicate;
import io.micrometer.observation.ObservationRegistry;

class ObservabilityAutoConfigurationTest {

    private final ObservationPredicate entryPoints = new ObservabilityAutoConfiguration().onlyEntryPointsStartTraces();
    private final ObservationPredicate noActuator =
            new ObservabilityAutoConfiguration.ServletActuatorFilter().noActuatorObservations();

    @Test
    void entryPointsMayStartATrace() {
        assertThat(entryPoints.test("http.server.requests", new Observation.Context())).isTrue();
        assertThat(entryPoints.test("spring.kafka.listener", new Observation.Context())).isTrue();
        // The gateway attaches the parent AFTER creation, when predicates already ran
        assertThat(entryPoints.test("http.client.requests", new Observation.Context())).isTrue();
    }

    @Test
    void backgroundWorkWithoutAParentIsDropped() {
        // e.g. the waiting-room ticker's Redis calls, the relay's polling query
        assertThat(entryPoints.test("spring.data.redis", new Observation.Context())).isFalse();
        assertThat(entryPoints.test("tasks.scheduled.execution", new Observation.Context())).isFalse();
    }

    @Test
    void anythingInsideATraceIsKept() {
        Observation parent = Observation.start("http.server.requests", ObservationRegistry.create());
        Observation.Context child = new Observation.Context();
        child.setParentObservation(parent);

        assertThat(entryPoints.test("spring.data.redis", child)).isTrue();
    }

    @Test
    void actuatorRequestsAreNeverObserved() {
        assertThat(noActuator.test("http.server.requests", request("/actuator/prometheus"))).isFalse();
        assertThat(noActuator.test("http.server.requests", request("/api/bookings"))).isTrue();
    }

    private static ServerRequestObservationContext request(String uri) {
        return new ServerRequestObservationContext(
                new MockHttpServletRequest("GET", uri), new MockHttpServletResponse());
    }
}
