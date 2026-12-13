package dev.flashseat.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.reactive.server.WebTestClient;

import dev.flashseat.gateway.filter.CorrelationIdFilter;

/**
 * Boots the REAL gateway (all beans, application.yml, security chain, routes)
 * on a random port and checks the rules from the outside, like a client would.
 *
 * <p>Why this test exists: the unit tests check single classes, but most
 * gateway bugs are <i>wiring</i> bugs (a misspelled property, filters in the
 * wrong order, a security rule shadowing another). Only a test that starts
 * the whole application catches those.
 *
 * <p>No Keycloak is needed: Spring only downloads Keycloak's signing keys
 * the first time it has to verify a token. Every request here is either
 * public or has no valid token, so it never gets that far.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewaySecurityIntegrationTest {

    /** The random port Spring Boot picked for this test run. */
    @Value("${local.server.port}")
    private int port;

    private WebTestClient client;

    @BeforeEach
    void setUp() {
        client = WebTestClient.bindToServer().baseUrl("http://localhost:" + port).build();
    }

    @Test
    void healthEndpointIsPublic() {
        client.get().uri("/actuator/health/liveness")
                .exchange()
                .expectStatus().isOk();
    }

    @Test
    void protectedEndpointWithoutTokenIsRejected() {
        client.get().uri("/api/gateway/me")
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    void garbageTokenIsRejected() {
        client.get().uri("/api/bookings")
                .header(HttpHeaders.AUTHORIZATION, "Bearer not.a.jwt")
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    void adminActuatorEndpointsAreNotPublic() {
        client.get().uri("/actuator/gateway/routes")
                .exchange()
                .expectStatus().isUnauthorized();
    }

    /**
     * Regression test: the correlation ID must be on EVERY response,
     * including ones Spring Security rejects before any route is matched.
     */
    @Test
    void rejectedRequestsStillGetACorrelationId() {
        client.get().uri("/api/bookings")
                .header(CorrelationIdFilter.HEADER, "client-id-42")
                .exchange()
                .expectStatus().isUnauthorized()
                .expectHeader().valueEquals(CorrelationIdFilter.HEADER, "client-id-42");
    }

    @Test
    void generatesCorrelationIdWhenClientSendsNone() {
        String id = client.get().uri("/actuator/health")
                .exchange()
                .expectStatus().isOk()
                .returnResult(String.class)
                .getResponseHeaders().getFirst(CorrelationIdFilter.HEADER);

        assertThat(id).hasSize(36); // a UUID
    }

    @Test
    void corsPreflightFromAngularDevServerIsAllowed() {
        client.options().uri("/api/bookings")
                .header(HttpHeaders.ORIGIN, "http://localhost:4200")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "Authorization, Idempotency-Key")
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "http://localhost:4200");
    }

    @Test
    void corsPreflightFromUnknownOriginIsRejected() {
        client.options().uri("/api/bookings")
                .header(HttpHeaders.ORIGIN, "https://evil.example")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                .exchange()
                .expectStatus().isForbidden();
    }
}
