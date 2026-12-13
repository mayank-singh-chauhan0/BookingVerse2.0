package dev.flashseat.inventory.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.web.servlet.MockMvc;

import dev.flashseat.common.event.EventEnvelope;
import dev.flashseat.common.event.ShowCreated;
import dev.flashseat.common.event.Topics;
import dev.flashseat.inventory.seat.domain.SeatStatus;
import dev.flashseat.inventory.seat.repository.ShowSeatRepository;
import dev.flashseat.inventory.seat.service.SeatHoldService;
import dev.flashseat.inventory.support.TestShows;
import dev.flashseat.inventory.support.TestcontainersConfiguration;
import tools.jackson.databind.json.JsonMapper;

/**
 * End to end inside inventory: a show.created message on real Kafka becomes
 * seat rows in real Postgres, which the public seat map API then serves.
 *
 * <p>Kafka is asynchronous, so after sending we can't assert immediately.
 * Awaitility polls until the condition is true (or fails after a timeout),
 * which is much better than a fixed Thread.sleep(): fast when things are fast,
 * patient when the machine is slow.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ShowCreatedToSeatMapIT {

    @Autowired
    KafkaTemplate<String, String> kafkaTemplate;
    @Autowired
    JsonMapper jsonMapper;
    @Autowired
    ShowSeatRepository showSeatRepository;
    @Autowired
    SeatHoldService seatHoldService;
    @Autowired
    MockMvc mockMvc;

    @Test
    void showCreatedEventCreatesSeatsThatAppearInThePublicSeatMap() throws Exception {
        ShowCreated show = TestShows.showWithSeats(12);
        publish(show);

        await().atMost(Duration.ofSeconds(30))
                .until(() -> showSeatRepository.countByIdShowIdAndStatus(show.showId(), SeatStatus.AVAILABLE) == 12);

        // Hold two seats, then check the map shows them as HELD. No token needed: the map is public.
        List<UUID> seats = TestShows.seatIds(show);
        seatHoldService.hold(show.showId(), seats.subList(0, 2), UUID.randomUUID());

        mockMvc.perform(get("/api/shows/{id}/seats", show.showId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(10))
                .andExpect(jsonPath("$.held").value(2))
                .andExpect(jsonPath("$.seats.length()").value(12))
                .andExpect(jsonPath("$.seats[0].row").value("A"))
                .andExpect(jsonPath("$.seats[0].number").value(1))
                .andExpect(jsonPath("$.seats[0].pricePaise").value(25_000))
                .andExpect(jsonPath("$.seats[0].status").value("HELD"))
                // Customers must not learn who holds a seat
                .andExpect(jsonPath("$.seats[0].bookingId").doesNotExist());
    }

    /** At-least-once delivery: the same message twice must not create seats twice (or fail). */
    @Test
    void duplicateShowCreatedMessageIsHarmless() {
        ShowCreated show = TestShows.showWithSeats(5);
        String sameMessage = toJson(show);
        kafkaTemplate.send(Topics.SHOW_CREATED, show.showId().toString(), sameMessage);
        kafkaTemplate.send(Topics.SHOW_CREATED, show.showId().toString(), sameMessage);

        // A later message on the same key (same partition) proves both duplicates were consumed
        ShowCreated marker = markerOnSamePartition(show);
        await().atMost(Duration.ofSeconds(30))
                .until(() -> showSeatRepository.countByIdShowIdAndStatus(marker.showId(), SeatStatus.AVAILABLE) == 1);

        assertThat(showSeatRepository.findByIdShowIdOrderByYAscXAsc(show.showId())).hasSize(5);
    }

    /** A message that isn't JSON must be skipped, not block everything behind it (poison pill). */
    @Test
    void malformedMessageDoesNotBlockLaterMessages() {
        String key = UUID.randomUUID().toString();
        kafkaTemplate.send(Topics.SHOW_CREATED, key, "this is { not json");

        ShowCreated good = TestShows.showWithSeats(3);
        // Same key = same partition = queued behind the bad message
        kafkaTemplate.send(Topics.SHOW_CREATED, key, toJson(good));

        await().atMost(Duration.ofSeconds(30))
                .until(() -> showSeatRepository.countByIdShowIdAndStatus(good.showId(), SeatStatus.AVAILABLE) == 3);
    }

    @Test
    void unknownShowIs404ProblemDetail() throws Exception {
        mockMvc.perform(get("/api/shows/{id}/seats", UUID.randomUUID()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.type").value("https://flashseat.dev/errors/not-found"));
    }

    @Test
    void invalidShowIdIs400NotA500() throws Exception {
        mockMvc.perform(get("/api/shows/not-a-uuid/seats"))
                .andExpect(status().isBadRequest());
    }

    private void publish(ShowCreated show) {
        kafkaTemplate.send(Topics.SHOW_CREATED, show.showId().toString(), toJson(show));
    }

    private String toJson(ShowCreated show) {
        return jsonMapper.writeValueAsString(
                EventEnvelope.of(Topics.SHOW_CREATED, show.showId().toString(), show, Clock.systemUTC()));
    }

    /** A 1-seat show published with the SAME Kafka key as {@code show}, so it lands behind it. */
    private ShowCreated markerOnSamePartition(ShowCreated show) {
        ShowCreated marker = TestShows.showWithSeats(1);
        kafkaTemplate.send(Topics.SHOW_CREATED, show.showId().toString(), toJson(marker));
        return marker;
    }
}
