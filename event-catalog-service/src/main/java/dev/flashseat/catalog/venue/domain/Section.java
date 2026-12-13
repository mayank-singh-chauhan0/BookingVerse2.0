package dev.flashseat.catalog.venue.domain;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;

/**
 * A price zone of a venue ("Silver", "Gold", ...). Every seat in a section
 * costs the same for a given show; the price itself is set per show.
 */
@Entity
@Table(name = "section")
public class Section {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    // LAZY: loading a section doesn't need to load its venue. (@ManyToOne is EAGER
    // by default in JPA, a common source of surprise extra queries.)
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "venue_id")
    private Venue venue;

    @Column(nullable = false)
    private String name;

    @Column(nullable = false)
    private int position;

    @OneToMany(mappedBy = "section", cascade = CascadeType.ALL, orphanRemoval = true)
    @OrderBy("y, x")
    private List<Seat> seats = new ArrayList<>();

    protected Section() {
    }

    /** Package-private: only {@link Venue#addSection} creates sections. */
    Section(Venue venue, String name, int position, List<String> rowLabels, int seatsPerRow, int firstRowY) {
        this.venue = venue;
        this.name = name;
        this.position = position;
        for (int row = 0; row < rowLabels.size(); row++) {
            for (int number = 1; number <= seatsPerRow; number++) {
                // x = column (0-based), y = row index across the WHOLE venue
                seats.add(new Seat(this, rowLabels.get(row), number, number - 1, firstRowY + row));
            }
        }
    }

    /** Row labels in front-to-back order, e.g. [A, B, C]. */
    public List<String> rowLabels() {
        return seats.stream().map(Seat::getRowLabel).distinct().toList();
    }

    public int rowCount() {
        return rowLabels().size();
    }

    public int seatsPerRow() {
        return seats.stream().mapToInt(Seat::getSeatNumber).max().orElse(0);
    }

    public UUID getId() {
        return id;
    }

    public Venue getVenue() {
        return venue;
    }

    public String getName() {
        return name;
    }

    public int getPosition() {
        return position;
    }

    public List<Seat> getSeats() {
        return Collections.unmodifiableList(seats);
    }
}
