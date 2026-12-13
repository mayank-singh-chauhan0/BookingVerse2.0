package dev.flashseat.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;

import dev.flashseat.gateway.support.FakeBackend;
import dev.flashseat.gateway.support.KeycloakJwts;
import dev.flashseat.gateway.support.TestcontainersConfiguration;
import reactor.core.publisher.Mono;

/**
 * The Redis token-bucket rate limiter, through the real gateway.
 *
 * <p>Limits are made tiny for the test: a bucket of 3 tokens, refilled at 1
 * per second. Sending 8 requests back to back must therefore let through
 * about 3 (maybe 4, if a second ticks over mid-test) and reject the rest with
 * 429. Each test uses its own user, so each has its own bucket.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "FLASHSEAT_RATE_LIMIT_PER_SECOND=1",
                "FLASHSEAT_RATE_LIMIT_BURST=3"
        })
@Import(TestcontainersConfiguration.class)
class RateLimitIT {

    private static final FakeBackend CATALOG = FakeBackend.start();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("CATALOG_SERVICE_URI", CATALOG::url);
    }

    @MockitoBean
    private ReactiveJwtDecoder keycloakDecoder;

    @Value("${local.server.port}")
    private int port;

    private WebTestClient client;

    @BeforeEach
    void setUp() {
        client = WebTestClient.bindToServer().baseUrl("http://localhost:" + port).build();
        // The token string is the user id: "Bearer alice" is user "alice"
        given(keycloakDecoder.decode(anyString()))
                .willAnswer(call -> Mono.just(KeycloakJwts.user(call.getArgument(0), call.getArgument(0))));
    }

    @Test
    void aFloodFromOneUserGets429AfterTheBurst() {
        List<Integer> statuses = burst("Bearer flooder", 8);

        assertThat(statuses.subList(0, 3)).as("the burst capacity is served").containsOnly(200);
        assertThat(statuses).filteredOn(status -> status == 429).hasSizeGreaterThanOrEqualTo(4);
    }

    @Test
    void eachUserHasTheirOwnBucket() {
        burst("Bearer greedy", 8);   // greedy empties their own bucket...

        client.get().uri("/api/events")
                .header(HttpHeaders.AUTHORIZATION, "Bearer polite")
                .exchange()
                .expectStatus().isOk();   // ...polite is unaffected
    }

    @Test
    void responsesTellTheClientHowManyRequestsAreLeft() {
        client.get().uri("/api/events")
                .header(HttpHeaders.AUTHORIZATION, "Bearer counter")
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("X-RateLimit-Remaining", "2");   // 3 - 1
    }

    /** Anonymous browsing is limited per client IP instead. */
    @Test
    void anonymousCallsAreLimitedByIp() {
        List<Integer> statuses = burst(null, 8);

        assertThat(statuses).contains(200).contains(429);
    }

    /** Sends {@code count} GET /api/events back to back and returns the status codes in order. */
    private List<Integer> burst(String authorization, int count) {
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            WebTestClient.RequestHeadersSpec<?> request = client.get().uri("/api/events");
            if (authorization != null) {
                request.header(HttpHeaders.AUTHORIZATION, authorization);
            }
            statuses.add(request.exchange().returnResult(String.class).getStatus().value());
        }
        return statuses;
    }
}
