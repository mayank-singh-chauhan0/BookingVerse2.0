package dev.flashseat.inventory.seat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import dev.flashseat.common.event.ShowCreated;
import dev.flashseat.inventory.seat.service.SeatBookingService;
import dev.flashseat.inventory.seat.service.SeatHoldService;
import dev.flashseat.inventory.seat.service.ShowSeatInitializer;
import dev.flashseat.inventory.support.TestShows;
import dev.flashseat.inventory.support.TestcontainersConfiguration;

/**
 * The live seat map: a seat change goes service → Spring event → (after commit)
 * Redis pub/sub → every instance's SSE streams. Runs against the real Redis
 * container, so the pub/sub round trip is real too.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class SeatStreamIT {

    private static final Duration WAIT = Duration.ofSeconds(15);

    @Autowired
    MockMvc mvc;
    @Autowired
    ShowSeatInitializer showSeatInitializer;
    @Autowired
    SeatHoldService seatHoldService;
    @Autowired
    SeatBookingService seatBookingService;

    @Test
    void watchersOfAShowSeeHoldsBookingsAndReleasesLive() throws Exception {
        ShowCreated show = TestShows.showWithSeats(3);
        showSeatInitializer.createSeats(show);
        List<UUID> seats = TestShows.seatIds(show).subList(0, 2);
        UUID bookingId = UUID.randomUUID();

        MvcResult stream = openStream(show.showId());   // public: no token
        await().atMost(WAIT).until(() -> content(stream).contains("event:ready"));

        seatHoldService.hold(show.showId(), seats, bookingId);
        await().atMost(WAIT).until(() -> content(stream).contains("\"status\":\"HELD\""));

        seatBookingService.confirm(show.showId(), seats, bookingId);
        await().atMost(WAIT).until(() -> content(stream).contains("\"status\":\"BOOKED\""));

        seatBookingService.unbook(show.showId(), seats, bookingId);
        await().atMost(WAIT).until(() -> content(stream).contains("\"status\":\"AVAILABLE\""));

        assertThat(content(stream)).contains("event:seats").contains(seats.getFirst().toString());
    }

    @Test
    void watchersOfAnotherShowSeeNothing() throws Exception {
        ShowCreated watched = TestShows.showWithSeats(1);
        ShowCreated other = TestShows.showWithSeats(1);
        showSeatInitializer.createSeats(watched);
        showSeatInitializer.createSeats(other);

        MvcResult stream = openStream(watched.showId());
        await().atMost(WAIT).until(() -> content(stream).contains("event:ready"));

        seatHoldService.hold(other.showId(), TestShows.seatIds(other), UUID.randomUUID());
        // A change on the watched show afterwards proves the stream is alive and in order
        seatHoldService.hold(watched.showId(), TestShows.seatIds(watched), UUID.randomUUID());
        await().atMost(WAIT).until(() -> content(stream).contains("\"status\":\"HELD\""));

        assertThat(content(stream)).doesNotContain(other.showId().toString());
    }

    private MvcResult openStream(UUID showId) throws Exception {
        return mvc.perform(get("/api/shows/{showId}/seats/stream", showId).accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted())
                .andReturn();
    }

    private static String content(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString();
    }
}
