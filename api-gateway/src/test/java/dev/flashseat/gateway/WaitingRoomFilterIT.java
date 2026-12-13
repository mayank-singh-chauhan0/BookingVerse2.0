package dev.flashseat.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;

import com.nimbusds.jose.jwk.source.ImmutableSecret;

import dev.flashseat.common.waitingroom.WaitingRoomContract;
import dev.flashseat.gateway.support.FakeBackend;
import dev.flashseat.gateway.support.KeycloakJwts;
import dev.flashseat.gateway.support.TestcontainersConfiguration;
import reactor.core.publisher.Mono;

/**
 * The WaitingRoom filter on POST /api/bookings, end to end through the real
 * gateway: real Redis (Testcontainers), real routes and filters, a fake
 * booking-service, and admission tokens signed exactly like waiting-room-service
 * signs them. Only Keycloak is mocked ({@code sub} = the token string, so
 * "user-a" is the user with id "user-a").
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                // Plenty of room: this class tests the waiting room, not the rate limiter
                "FLASHSEAT_RATE_LIMIT_PER_SECOND=1000",
                "FLASHSEAT_RATE_LIMIT_BURST=1000"
        })
@Import(TestcontainersConfiguration.class)
class WaitingRoomFilterIT {

    private static final String SECRET = "test-admission-secret-0123456789-abcdef";
    private static final FakeBackend BOOKING_SERVICE = FakeBackend.start();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("BOOKING_SERVICE_URI", BOOKING_SERVICE::url);
        registry.add("ADMISSION_TOKEN_SECRET", () -> SECRET);
    }

    @MockitoBean
    private ReactiveJwtDecoder keycloakDecoder;

    @Autowired
    private ReactiveStringRedisTemplate redis;

    @Value("${local.server.port}")
    private int port;

    private WebTestClient client;
    private final NimbusJwtEncoder admissionSigner =
            new NimbusJwtEncoder(new ImmutableSecret<>(WaitingRoomContract.admissionKey(SECRET)));

    @BeforeEach
    void setUp() {
        client = WebTestClient.bindToServer().baseUrl("http://localhost:" + port).build();
        BOOKING_SERVICE.reset();
        given(keycloakDecoder.decode(anyString()))
                .willAnswer(call -> Mono.just(KeycloakJwts.user(call.getArgument(0), call.getArgument(0))));
    }

    @Test
    void aNormalShowNeedsNoAdmissionAndTheBodyReachesTheService() {
        UUID show = UUID.randomUUID();
        String body = bookingBody(show);

        book("user-a", body, null).expectStatus().isOk();

        // CacheRequestBody read the body for us, and booking-service still got all of it
        assertThat(BOOKING_SERVICE.received()).singleElement()
                .satisfies(request -> assertThat(request.body()).isEqualTo(body));
    }

    @Test
    void aHighDemandShowWithoutATokenIsSentToTheQueue() {
        UUID show = highDemandShow();

        book("user-a", bookingBody(show), null)
                .expectStatus().isForbidden()
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectBody()
                .jsonPath("$.type").isEqualTo("https://flashseat.dev/errors/admission-required")
                .jsonPath("$.status").isEqualTo(403);

        assertThat(BOOKING_SERVICE.received()).as("rejected at the edge").isEmpty();
    }

    @Test
    void aValidAdmissionTokenLetsTheBookingThrough() {
        UUID show = highDemandShow();

        book("user-a", bookingBody(show), admission("user-a", show, Duration.ofMinutes(10)))
                .expectStatus().isOk();

        assertThat(BOOKING_SERVICE.received()).hasSize(1);
    }

    @Test
    void aTokenCannotBeGivenToSomeoneElse() {
        UUID show = highDemandShow();

        book("user-b", bookingBody(show), admission("user-a", show, Duration.ofMinutes(10)))
                .expectStatus().isForbidden()
                .expectBody().jsonPath("$.detail").isEqualTo("The admission token belongs to another user.");
    }

    @Test
    void aTokenForAQuietShowDoesNotOpenABusyOne() {
        UUID busy = highDemandShow();
        UUID quiet = UUID.randomUUID();

        book("user-a", bookingBody(busy), admission("user-a", quiet, Duration.ofMinutes(10)))
                .expectStatus().isForbidden()
                .expectBody().jsonPath("$.detail").isEqualTo("The admission token is for a different show.");
    }

    @Test
    void anExpiredTokenIsRejected() {
        UUID show = highDemandShow();

        // Expired 5 minutes ago: well past the decoder's 60 s clock-skew allowance
        book("user-a", bookingBody(show), admission("user-a", show, Duration.ofMinutes(-5)))
                .expectStatus().isForbidden()
                .expectBody().jsonPath("$.type").isEqualTo("https://flashseat.dev/errors/admission-invalid");
    }

    @Test
    void aTokenSignedWithAnotherSecretIsRejected() {
        UUID show = highDemandShow();
        NimbusJwtEncoder forger = new NimbusJwtEncoder(new ImmutableSecret<>(
                WaitingRoomContract.admissionKey("not-the-real-secret-but-long-enough-0123")));

        book("user-a", bookingBody(show), sign(forger, "user-a", show, Duration.ofMinutes(10)))
                .expectStatus().isForbidden()
                .expectBody().jsonPath("$.type").isEqualTo("https://flashseat.dev/errors/admission-invalid");
    }

    /** A body without a readable showId is booking-service's to reject (400), not ours. */
    @Test
    void aBodyWithoutShowIdIsLeftToTheService() {
        book("user-a", "{\"seatIds\":[]}", null).expectStatus().isOk();

        assertThat(BOOKING_SERVICE.received()).hasSize(1);
    }

    /** Only creating a booking is guarded: reading your bookings isn't. */
    @Test
    void otherBookingCallsAreNotChecked() {
        highDemandShow();

        client.get().uri("/api/bookings/" + UUID.randomUUID())
                .header(HttpHeaders.AUTHORIZATION, "Bearer user-a")
                .exchange()
                .expectStatus().isOk();
    }

    @Test
    void anonymousCallsAreStoppedBySecurityFirst() {
        client.post().uri("/api/bookings")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(bookingBody(highDemandShow()))
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    void anUnknownKeycloakTokenIsStillA401() {
        given(keycloakDecoder.decode("bad")).willReturn(Mono.error(new BadJwtException("bad")));

        book("bad", bookingBody(UUID.randomUUID()), null).expectStatus().isUnauthorized();
    }

    // ---- helpers

    private WebTestClient.ResponseSpec book(String user, String body, String admissionToken) {
        WebTestClient.RequestBodySpec request = client.post().uri("/api/bookings")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + user)
                .contentType(MediaType.APPLICATION_JSON);
        if (admissionToken != null) {
            request.header(WaitingRoomContract.ADMISSION_HEADER, admissionToken);
        }
        return request.bodyValue(body).exchange();
    }

    /** What waiting-room-service does when it opens a queue: the config key marks the show high-demand. */
    private UUID highDemandShow() {
        UUID show = UUID.randomUUID();
        redis.opsForHash().put(WaitingRoomContract.configKey(show), "rate", "5").block();
        return show;
    }

    private static String bookingBody(UUID show) {
        return "{\"showId\":\"" + show + "\",\"seatIds\":[\"" + UUID.randomUUID() + "\"]}";
    }

    private String admission(String userId, UUID show, Duration validFor) {
        return sign(admissionSigner, userId, show, validFor);
    }

    /** Same claims as waiting-room-service's AdmissionTokenIssuer. */
    private static String sign(NimbusJwtEncoder signer, String userId, UUID show, Duration validFor) {
        Instant now = Instant.now();
        Instant expiresAt = now.plus(validFor);
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(WaitingRoomContract.TOKEN_ISSUER)
                .subject(userId)
                .claim(WaitingRoomContract.SHOW_ID_CLAIM, show.toString())
                .issuedAt(validFor.isNegative() ? expiresAt.minusSeconds(600) : now)
                .expiresAt(expiresAt)
                .id(UUID.randomUUID().toString())
                .build();
        return signer.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
    }
}
