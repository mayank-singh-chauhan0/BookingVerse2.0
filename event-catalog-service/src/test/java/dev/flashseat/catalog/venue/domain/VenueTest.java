package dev.flashseat.catalog.venue.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

/** Pure domain logic: how a compact layout becomes individual seats with grid positions. */
class VenueTest {

    @Test
    void generatesSeatsRowByRowWithGridPositions() {
        Venue venue = new Venue("Screen 1", "Mumbai", null, Instant.now());
        Section silver = venue.addSection("Silver", List.of("A", "B"), 3);

        assertThat(silver.getSeats()).hasSize(6);
        Seat firstSeat = silver.getSeats().getFirst();
        assertThat(firstSeat.getRowLabel()).isEqualTo("A");
        assertThat(firstSeat.getSeatNumber()).isEqualTo(1);
        assertThat(firstSeat.getX()).isZero();
        assertThat(firstSeat.getY()).isZero();

        Seat lastSeat = silver.getSeats().getLast();
        assertThat(lastSeat.getRowLabel()).isEqualTo("B");
        assertThat(lastSeat.getSeatNumber()).isEqualTo(3);
        assertThat(lastSeat.getX()).isEqualTo(2);
        assertThat(lastSeat.getY()).isEqualTo(1);
    }

    @Test
    void laterSectionsAreDrawnBehindEarlierOnes() {
        Venue venue = new Venue("Screen 1", "Mumbai", null, Instant.now());
        venue.addSection("Silver", List.of("A", "B"), 10);
        Section gold = venue.addSection("Gold", List.of("C"), 8);

        assertThat(gold.getPosition()).isEqualTo(1);
        // Silver used rows y=0 and y=1, so Gold's first row is y=2
        assertThat(gold.getSeats()).allMatch(seat -> seat.getY() == 2);
        assertThat(venue.totalSeats()).isEqualTo(28);
    }

    @Test
    void sectionReportsItsLayoutBack() {
        Venue venue = new Venue("Screen 1", "Mumbai", null, Instant.now());
        Section section = venue.addSection("Recliner", List.of("X", "Y"), 6);

        assertThat(section.rowLabels()).containsExactly("X", "Y");
        assertThat(section.seatsPerRow()).isEqualTo(6);
    }
}
