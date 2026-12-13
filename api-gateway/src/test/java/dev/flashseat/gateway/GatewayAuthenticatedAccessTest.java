package dev.flashseat.gateway;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;

import reactor.core.publisher.Mono;

/**
 * The "happy path" partner of {@link GatewaySecurityIntegrationTest}: what
 * happens AFTER a token has been accepted (role mapping, role-based rules,
 * admin endpoints).
 *
 * <p>Real tokens need a running Keycloak. Instead, we replace the one bean
 * that talks to Keycloak, the {@link ReactiveJwtDecoder}, with a Mockito stub
 * that turns fixed strings ("user-token", "admin-token") into Jwt objects
 * shaped exactly like Keycloak's. Everything after decoding (our role
 * converter, the security rules, the controllers, actuator) is the real code.
 *
 * <p>This lives in its own class on purpose: {@code @MockitoBean} changes the
 * Spring context, and {@link GatewaySecurityIntegrationTest} should keep
 * testing with the REAL decoder.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayAuthenticatedAccessTest {

    @MockitoBean
    private ReactiveJwtDecoder jwtDecoder;

    @Value("${local.server.port}")
    private int port;

    private WebTestClient client;

    @BeforeEach
    void setUp() {
        client = WebTestClient.bindToServer().baseUrl("http://localhost:" + port).build();

        // Any token we don't recognise is invalid, like a real decoder would say.
        given(jwtDecoder.decode(anyString())).willReturn(Mono.error(new BadJwtException("invalid token")));
        given(jwtDecoder.decode("user-token")).willReturn(Mono.just(keycloakJwt("user-token", "user1", "USER")));
        given(jwtDecoder.decode("admin-token"))
                .willReturn(Mono.just(keycloakJwt("admin-token", "admin1", "USER", "ORGANIZER", "ADMIN")));
    }

    @Test
    void whoAmIShowsUsernameAndMappedRoles() {
        client.get().uri("/api/gateway/me")
                .header(HttpHeaders.AUTHORIZATION, "Bearer user-token")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.username").isEqualTo("user1")
                .jsonPath("$.roles[?(@ == 'ROLE_USER')]").exists()
                .jsonPath("$.roles[?(@ == 'ROLE_ADMIN')]").doesNotExist();
    }

    @Test
    void normalUserCannotSeeAdminEndpoints() {
        client.get().uri("/actuator/gateway/routes")
                .header(HttpHeaders.AUTHORIZATION, "Bearer user-token")
                .exchange()
                .expectStatus().isForbidden();
    }

    /** Regression test: the endpoint must actually exist (Gateway 5 turns it off by default). */
    @Test
    void adminCanListGatewayRoutes() {
        client.get().uri("/actuator/gateway/routes")
                .header(HttpHeaders.AUTHORIZATION, "Bearer admin-token")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$[?(@.route_id == 'booking-service')]").exists();
    }

    /** "read-only" access: even an admin must not be able to change routes at runtime. */
    @Test
    void adminCannotRefreshOrChangeRoutes() {
        client.post().uri("/actuator/gateway/refresh")
                .header(HttpHeaders.AUTHORIZATION, "Bearer admin-token")
                .exchange()
                .expectStatus().value(status -> org.assertj.core.api.Assertions.assertThat(status)
                        .as("POST to a read-only endpoint must not succeed")
                        .isGreaterThanOrEqualTo(400));
    }

    /** Builds a Jwt with the same claim layout Keycloak uses. */
    private static Jwt keycloakJwt(String tokenValue, String username, String... realmRoles) {
        Instant now = Instant.now();
        return Jwt.withTokenValue(tokenValue)
                .header("alg", "RS256")
                .subject("sub-" + username)
                .issuer("http://localhost:8180/realms/flashseat")
                .issuedAt(now)
                .expiresAt(now.plusSeconds(900))
                .claim("preferred_username", username)
                .claim("email", username + "@flashseat.dev")
                .claim("realm_access", Map.of("roles", List.of(realmRoles)))
                .build();
    }
}
