package dev.flashseat.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.testcontainers.kafka.KafkaContainer;

import dev.flashseat.catalog.support.TestcontainersConfiguration;
import dev.flashseat.common.event.EventEnvelope;
import dev.flashseat.common.event.ShowCreated;
import dev.flashseat.common.event.Topics;
import dev.flashseat.common.security.KeycloakRealmRoleConverter;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The catalog API from the outside: real HTTP handling (MockMvc), real
 * security rules, real Postgres (Flyway migrations included) and real Kafka.
 *
 * <p>Logged-in users are simulated with spring-security-test's {@code jwt()}:
 * it skips signature checking (no Keycloak needed) but builds the same kind of
 * Authentication our app builds, using our real KeycloakRealmRoleConverter.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class CatalogApiIT {

    private static final TypeReference<EventEnvelope<ShowCreated>> SHOW_CREATED = new TypeReference<>() {
    };

    @Autowired
    MockMvc mvc;
    @Autowired
    JsonMapper json;
    @Autowired
    KafkaContainer kafka;

    // ------------------------------------------------------------------ happy path

    @Test
    void venueEventAndShowAreCreatedAndShowCreatedCarriesEverySeat() throws Exception {
        JsonNode venue = createVenue("Mumbai");
        assertThat(venue.get("totalSeats").asInt()).isEqualTo(28);
        String silverId = venue.at("/sections/0/id").asString();
        String goldId = venue.at("/sections/1/id").asString();

        String eventId = createEvent("org-1");

        JsonNode show = body(mvc.perform(post("/api/events/{id}/shows", eventId).with(organizer("org-1"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(showJson(venue.get("id").asString(), silverId, 20_000, goldId, 35_000)))
                .andExpect(status().isCreated())
                .andExpect(header().exists("Location")));
        String showId = show.get("id").asString();

        // The Kafka message inventory will consume
        EventEnvelope<ShowCreated> message = awaitShowCreated(showId);
        assertThat(message.eventType()).isEqualTo("show.created");
        assertThat(message.aggregateId()).isEqualTo(showId);
        assertThat(message.payload().seats()).hasSize(28);
        assertThat(message.payload().seats())
                .filteredOn(seat -> seat.sectionName().equals("Gold"))
                .hasSize(8)
                .allMatch(seat -> seat.pricePaise() == 35_000 && seat.rowLabel().equals("C"));

        // Public read: event details with the show and its prices, no token needed
        mvc.perform(get("/api/events/{id}", eventId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.shows.length()").value(1))
                .andExpect(jsonPath("$.shows[0].venue.city").value("Mumbai"))
                .andExpect(jsonPath("$.shows[0].prices[1].sectionName").value("Gold"))
                .andExpect(jsonPath("$.shows[0].prices[1].pricePaise").value(35_000));
    }

    @Test
    void eventsCanBeFilteredByCityCaseInsensitively() throws Exception {
        JsonNode venue = createVenue("Pune");
        String eventId = createEvent("org-1");
        mvc.perform(post("/api/events/{id}/shows", eventId).with(organizer("org-1"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(showJson(venue.get("id").asString(), venue.at("/sections/0/id").asString(), 100,
                                venue.at("/sections/1/id").asString(), 200)))
                .andExpect(status().isCreated());

        assertThat(eventIdsIn(mvc.perform(get("/api/events").param("city", "PUNE")))).contains(eventId);
        assertThat(eventIdsIn(mvc.perform(get("/api/events").param("city", "Delhi")))).doesNotContain(eventId);
        assertThat(eventIdsIn(mvc.perform(get("/api/events").param("category", "MOVIE")))).contains(eventId);
        assertThat(eventIdsIn(mvc.perform(get("/api/events").param("category", "CONCERT")))).doesNotContain(eventId);
    }

    // ------------------------------------------------------------------ security

    @Test
    void onlyAdminsCreateVenues() throws Exception {
        mvc.perform(post("/api/venues").contentType(MediaType.APPLICATION_JSON).content(venueJson("Mumbai")))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/venues").with(user()).contentType(MediaType.APPLICATION_JSON).content(venueJson("Mumbai")))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/venues").with(organizer("org-1")).contentType(MediaType.APPLICATION_JSON)
                        .content(venueJson("Mumbai")))
                .andExpect(status().isForbidden());
    }

    @Test
    void plainUsersCannotCreateEvents() throws Exception {
        mvc.perform(post("/api/events").with(user()).contentType(MediaType.APPLICATION_JSON).content(eventJson()))
                .andExpect(status().isForbidden());
    }

    @Test
    void organizersCanOnlyAddShowsToTheirOwnEventsButAdminsToAny() throws Exception {
        JsonNode venue = createVenue("Mumbai");
        String eventId = createEvent("org-1");
        String body = showJson(venue.get("id").asString(), venue.at("/sections/0/id").asString(), 100,
                venue.at("/sections/1/id").asString(), 200);

        mvc.perform(post("/api/events/{id}/shows", eventId).with(organizer("org-2"))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.type").value("https://flashseat.dev/errors/not-event-owner"));

        mvc.perform(post("/api/events/{id}/shows", eventId).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated());
    }

    // ------------------------------------------------------------------ validation

    @Test
    void invalidVenueBodyIs400WithFieldErrors() throws Exception {
        String invalid = """
                { "name": "", "city": "Mumbai",
                  "sections": [ { "name": "Silver", "rowLabels": ["a"], "seatsPerRow": 0 } ] }
                """;
        mvc.perform(post("/api/venues").with(admin()).contentType(MediaType.APPLICATION_JSON).content(invalid))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.name").exists())
                .andExpect(jsonPath("$.errors['sections[0].seatsPerRow']").exists())
                .andExpect(jsonPath("$.errors['sections[0].rowLabels[0]']").exists());
    }

    @Test
    void rowLabelUsedInTwoSectionsIs422() throws Exception {
        String duplicateRows = """
                { "name": "Screen 9", "city": "Mumbai",
                  "sections": [ { "name": "Silver", "rowLabels": ["A","B"], "seatsPerRow": 5 },
                                { "name": "Gold",   "rowLabels": ["B"],     "seatsPerRow": 5 } ] }
                """;
        mvc.perform(post("/api/venues").with(admin()).contentType(MediaType.APPLICATION_JSON).content(duplicateRows))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.type").value("https://flashseat.dev/errors/invalid-venue-layout"));
    }

    @Test
    void showRulesAreEnforced() throws Exception {
        JsonNode venue = createVenue("Mumbai");
        String venueId = venue.get("id").asString();
        String silverId = venue.at("/sections/0/id").asString();
        String goldId = venue.at("/sections/1/id").asString();
        String eventId = createEvent("org-1");

        // Gold has no price
        String missingPrice = """
                { "venueId": "%s", "startsAt": "%s", "saleOpensAt": "%s", "saleClosesAt": "%s",
                  "prices": [ { "sectionId": "%s", "pricePaise": 100 } ] }
                """.formatted(venueId, inDays(2), Instant.now(), inDays(1), silverId);
        expectProblem(postShow(eventId, missingPrice), 422, "invalid-prices");

        // Show in the past
        String past = """
                { "venueId": "%s", "startsAt": "%s", "saleOpensAt": "%s", "saleClosesAt": "%s",
                  "prices": [ { "sectionId": "%s", "pricePaise": 100 }, { "sectionId": "%s", "pricePaise": 100 } ] }
                """.formatted(venueId, inDays(-1), inDays(-3), inDays(-2), silverId, goldId);
        expectProblem(postShow(eventId, past), 422, "invalid-show-times");

        // Venue that doesn't exist
        expectProblem(postShow(eventId, showJson(UUID.randomUUID().toString(), silverId, 1, goldId, 1)),
                422, "unknown-venue");

        // Event that doesn't exist (it's in the URL, so this one IS a 404)
        mvc.perform(post("/api/events/{id}/shows", UUID.randomUUID()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content(showJson(venueId, silverId, 1, goldId, 1)))
                .andExpect(status().isNotFound());
    }

    @Test
    void clientMistakesInTheUrlAre4xxNot500() throws Exception {
        mvc.perform(get("/api/events/not-a-uuid")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/events/{id}", UUID.randomUUID())).andExpect(status().isNotFound());
        mvc.perform(get("/api/events").param("category", "NOT_A_CATEGORY")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/events").param("size", "1000")).andExpect(status().isBadRequest());
    }

    // ------------------------------------------------------------------ helpers

    /** Silver: rows A,B x 10 seats; Gold: row C x 8 seats = 28 seats. */
    private JsonNode createVenue(String city) throws Exception {
        return body(mvc.perform(post("/api/venues").with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content(venueJson(city)))
                .andExpect(status().isCreated()));
    }

    private static String venueJson(String city) {
        return """
                { "name": "Screen %s", "city": "%s", "address": "Main road",
                  "sections": [ { "name": "Silver", "rowLabels": ["A","B"], "seatsPerRow": 10 },
                                { "name": "Gold",   "rowLabels": ["C"],     "seatsPerRow": 8 } ] }
                """.formatted(UUID.randomUUID(), city);
    }

    private String createEvent(String organizerSub) throws Exception {
        return body(mvc.perform(post("/api/events").with(organizer(organizerSub))
                        .contentType(MediaType.APPLICATION_JSON).content(eventJson()))
                .andExpect(status().isCreated())).get("id").asString();
    }

    private static String eventJson() {
        return """
                { "title": "Midnight Premiere", "description": "A test film", "category": "MOVIE" }
                """;
    }

    private static String showJson(String venueId, String silverId, long silverPaise, String goldId, long goldPaise) {
        return """
                { "venueId": "%s", "startsAt": "%s", "saleOpensAt": "%s", "saleClosesAt": "%s",
                  "highDemand": true,
                  "prices": [ { "sectionId": "%s", "pricePaise": %d }, { "sectionId": "%s", "pricePaise": %d } ] }
                """.formatted(venueId, inDays(2), Instant.now(), inDays(1), silverId, silverPaise, goldId, goldPaise);
    }

    private ResultActions postShow(String eventId, String body) throws Exception {
        return mvc.perform(post("/api/events/{id}/shows", eventId).with(organizer("org-1"))
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static void expectProblem(ResultActions result, int status, String type) throws Exception {
        result.andExpect(status().is(status))
                .andExpect(jsonPath("$.type").value("https://flashseat.dev/errors/" + type));
    }

    private static Instant inDays(int days) {
        return Instant.now().plus(days, ChronoUnit.DAYS);
    }

    private JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private List<String> eventIdsIn(ResultActions result) throws Exception {
        JsonNode page = body(result.andExpect(status().isOk()));
        return page.get("content").valueStream().map(event -> event.get("id").asString()).toList();
    }

    /** Reads show.created from the real Kafka topic until the message for {@code showId} shows up. */
    private EventEnvelope<ShowCreated> awaitShowCreated(String showId) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of(Topics.SHOW_CREATED));
            Instant deadline = Instant.now().plusSeconds(30);
            while (Instant.now().isBefore(deadline)) {
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
                    if (showId.equals(record.key())) {
                        return json.readValue(record.value(), SHOW_CREATED);
                    }
                }
            }
        }
        return fail("No show.created message for show " + showId + " within 30 seconds");
    }

    // ------------------------------------------------------------------ fake logged-in users

    private static RequestPostProcessor admin() {
        return as("admin-sub", "admin1", "USER", "ORGANIZER", "ADMIN");
    }

    private static RequestPostProcessor organizer(String sub) {
        return as(sub, sub, "USER", "ORGANIZER");
    }

    private static RequestPostProcessor user() {
        return as("user-sub", "user1", "USER");
    }

    /** A JWT shaped like Keycloak's, turned into authorities by OUR converter. */
    private static RequestPostProcessor as(String sub, String username, String... realmRoles) {
        return jwt()
                .jwt(token -> token.subject(sub)
                        .claim("preferred_username", username)
                        .claim("realm_access", Map.of("roles", List.of(realmRoles))))
                .authorities(new KeycloakRealmRoleConverter());
    }
}
