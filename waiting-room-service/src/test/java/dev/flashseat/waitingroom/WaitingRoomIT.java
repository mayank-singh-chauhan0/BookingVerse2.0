package dev.flashseat.waitingroom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import dev.flashseat.common.event.EventEnvelope;
import dev.flashseat.common.event.ShowCreated;
import dev.flashseat.common.event.Topics;
import dev.flashseat.common.security.KeycloakRealmRoleConverter;
import dev.flashseat.common.waitingroom.WaitingRoomContract;
import dev.flashseat.waitingroom.queue.QueueStatus;
import dev.flashseat.waitingroom.queue.QueueStatus.State;
import dev.flashseat.waitingroom.queue.QueueStore;
import dev.flashseat.waitingroom.queue.WaitingRoomService;
import dev.flashseat.waitingroom.support.TestcontainersConfiguration;
import tools.jackson.databind.json.JsonMapper;

/**
 * The waiting room on real Redis and Kafka. The admission ticker runs for real
 * (every second); the default rate is lowered to 2 users/s so the pacing is
 * visible in a few seconds.
 */
@SpringBootTest(properties = "flashseat.waiting-room.default-rate-per-second=2")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class WaitingRoomIT {

    private static final Duration WAIT = Duration.ofSeconds(30);

    @Autowired
    MockMvc mvc;
    @Autowired
    WaitingRoomService waitingRoom;
    @Autowired
    QueueStore store;
    @Autowired
    KafkaTemplate<String, String> kafkaTemplate;
    @Autowired
    JsonMapper jsonMapper;
    @Value("${flashseat.waiting-room.admission-secret}")
    String admissionSecret;

    @Test
    void highDemandShowCreatedOnKafkaOpensAQueueAndOthersDoNot() throws Exception {
        // Sale opens later, so the ticker can't admit the user before we look
        ShowCreated highDemand = show(true, Instant.now().plus(10, ChronoUnit.MINUTES));
        ShowCreated normal = show(false, Instant.now().plus(10, ChronoUnit.MINUTES));
        publish(highDemand);
        publish(normal);

        await().atMost(WAIT).until(() -> store.config(highDemand.showId()).isPresent());
        mvc.perform(post("/api/waiting-room/{id}/join", highDemand.showId()).with(user("kafka-user")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("WAITING"));
        // A normal show never gets a queue: the client is told to book directly
        mvc.perform(post("/api/waiting-room/{id}/join", normal.showId()).with(user("kafka-user")))
                .andExpect(jsonPath("$.state").value("NOT_REQUIRED"));
        assertThat(store.config(normal.showId())).isEmpty();
    }

    /** 6 users, 2 admitted per second: first come, first served, and spread over ~3 seconds. */
    @Test
    void usersAreAdmittedInOrderAtTheConfiguredRate() {
        UUID showId = openShow(Instant.now().minusSeconds(1));
        List<String> users = List.of("u1", "u2", "u3", "u4", "u5", "u6");
        for (String user : users) {
            assertThat(waitingRoom.join(showId, user).state()).isIn(State.WAITING, State.ADMITTED);
            sleepMillis(5);   // distinct arrival times
        }

        await().atMost(WAIT).until(() -> users.stream()
                .allMatch(user -> waitingRoom.status(showId, user).state() == State.ADMITTED));

        List<Instant> admittedAt = new ArrayList<>();
        users.forEach(user -> admittedAt.add(store.admittedAt(showId, user).orElseThrow()));
        assertThat(admittedAt).isSorted();
        // 2/s: the last pair goes through at least ~2 s after the first pair
        assertThat(Duration.between(admittedAt.getFirst(), admittedAt.getLast()))
                .isGreaterThanOrEqualTo(Duration.ofMillis(1500));
    }

    @Test
    void admittedUserGetsATokenForThisShowSignedWithTheSharedSecret() {
        UUID showId = openShow(Instant.now().minusSeconds(1));
        waitingRoom.join(showId, "token-user");
        await().atMost(WAIT).until(() -> waitingRoom.status(showId, "token-user").state() == State.ADMITTED);

        QueueStatus status = waitingRoom.status(showId, "token-user");
        Jwt token = NimbusJwtDecoder.withSecretKey(WaitingRoomContract.admissionKey(admissionSecret))
                .macAlgorithm(MacAlgorithm.HS256).build()
                .decode(status.admissionToken());
        assertThat(token.getSubject()).isEqualTo("token-user");
        assertThat(token.getClaimAsString(WaitingRoomContract.SHOW_ID_CLAIM)).isEqualTo(showId.toString());
        // Read as a string: getIssuer() expects a URL, and our issuer is a plain name
        assertThat(token.getClaimAsString("iss")).isEqualTo(WaitingRoomContract.TOKEN_ISSUER);
        assertThat(token.getExpiresAt()).isEqualTo(status.admissionExpiresAt());

        // Asking again does NOT extend the admission
        assertThat(waitingRoom.status(showId, "token-user").admissionExpiresAt())
                .isEqualTo(status.admissionExpiresAt());
    }

    @Test
    void beforeTheSaleOpensTheQueueFillsButNobodyIsAdmitted() {
        UUID showId = openShow(Instant.now().plus(10, ChronoUnit.MINUTES));
        waitingRoom.join(showId, "early-1");
        waitingRoom.join(showId, "early-2");

        sleepMillis(2500);   // two ticks
        QueueStatus status = waitingRoom.status(showId, "early-1");
        assertThat(status.state()).isEqualTo(State.WAITING);
        assertThat(status.queueSize()).isEqualTo(2);
        assertThat(status.estimatedWaitSeconds()).isGreaterThan(9 * 60L);   // includes the 10 min until opening
    }

    @Test
    void joiningTwiceKeepsYourPlaceAndLeavingGivesItUp() throws Exception {
        UUID showId = openShow(Instant.now().plus(10, ChronoUnit.MINUTES));
        waitingRoom.join(showId, "first");
        waitingRoom.join(showId, "second");
        long secondsPlace = waitingRoom.status(showId, "second").position();

        mvc.perform(post("/api/waiting-room/{id}/join", showId).with(user("second")))
                .andExpect(jsonPath("$.position").value(secondsPlace));
        mvc.perform(delete("/api/waiting-room/{id}", showId).with(user("second")))
                .andExpect(status().isNoContent());
        mvc.perform(get("/api/waiting-room/{id}/status", showId).with(user("second")))
                .andExpect(jsonPath("$.state").value("NOT_IN_QUEUE"))
                .andExpect(jsonPath("$.queueSize").value(1));
    }

    /** The SSE stream sends status events and ends with the one carrying the token. */
    @Test
    void streamPushesPositionUntilAdmitted() throws Exception {
        UUID showId = openShow(Instant.now().minusSeconds(1));
        waitingRoom.join(showId, "streamer");

        MvcResult result = mvc.perform(get("/api/waiting-room/{id}/stream", showId).with(user("streamer"))
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted())
                .andReturn();

        await().atMost(WAIT).untilAsserted(() -> assertThat(result.getResponse().getContentAsString())
                .contains("event:status")
                .contains("\"state\":\"ADMITTED\"")
                .contains("\"admissionToken\":\"ey"));
    }

    @Test
    void onlyAdminsChangeTheRate() throws Exception {
        UUID showId = openShow(Instant.now().plus(10, ChronoUnit.MINUTES));
        String body = "{\"perSecond\":500}";

        mvc.perform(put("/api/waiting-room/{id}/rate", showId).with(user("someone"))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        mvc.perform(put("/api/waiting-room/{id}/rate", showId).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isNoContent());
        assertThat(store.config(showId).orElseThrow().ratePerSecond()).isEqualTo(500);

        mvc.perform(put("/api/waiting-room/{id}/rate", UUID.randomUUID()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isNotFound());
        mvc.perform(put("/api/waiting-room/{id}/rate", showId).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"perSecond\":0}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void anonymousUsersCannotQueue() throws Exception {
        mvc.perform(post("/api/waiting-room/{id}/join", UUID.randomUUID()))
                .andExpect(status().isUnauthorized());
    }

    // ---- helpers ----

    private UUID openShow(Instant saleOpensAt) {
        UUID showId = UUID.randomUUID();
        waitingRoom.openQueue(showId, saleOpensAt, Instant.now().plus(1, ChronoUnit.DAYS));
        return showId;
    }

    private static ShowCreated show(boolean highDemand, Instant saleOpensAt) {
        Instant startsAt = Instant.now().plus(2, ChronoUnit.DAYS);
        return new ShowCreated(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), startsAt, saleOpensAt,
                startsAt.minus(1, ChronoUnit.HOURS), highDemand, List.of());
    }

    private void publish(ShowCreated show) {
        kafkaTemplate.send(Topics.SHOW_CREATED, show.showId().toString(), jsonMapper.writeValueAsString(
                EventEnvelope.of(Topics.SHOW_CREATED, show.showId().toString(), show, Clock.systemUTC())));
    }

    private static void sleepMillis(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static RequestPostProcessor user(String sub) {
        return as(sub, "USER");
    }

    private static RequestPostProcessor admin() {
        return as("admin-sub", "USER", "ADMIN");
    }

    /** A JWT shaped like Keycloak's, turned into authorities by OUR converter. */
    private static RequestPostProcessor as(String sub, String... realmRoles) {
        return jwt()
                .jwt(token -> token.subject(sub)
                        .claim("preferred_username", sub)
                        .claim("realm_access", Map.of("roles", List.of(realmRoles))))
                .authorities(new KeycloakRealmRoleConverter());
    }
}
