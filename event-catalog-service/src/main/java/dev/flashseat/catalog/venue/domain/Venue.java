package dev.flashseat.catalog.venue.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;

/**
 * A physical place with a fixed seat layout, e.g. "Screen 1" of a cinema.
 *
 * <p>The venue is an <b>aggregate root</b>: sections and seats are only created
 * through it ({@link #addSection}), and saved with it ({@code cascade = ALL}).
 * Nobody creates a loose Seat that belongs to no venue.
 *
 * <p>JPA needs a no-argument constructor; it's {@code protected} so our own code
 * can't create a half-initialised venue with it.
 */
@Entity
@Table(name = "venue")
public class Venue {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false)
    private String name;

    @Column(nullable = false)
    private String city;

    private String address;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @OneToMany(mappedBy = "venue", cascade = CascadeType.ALL, orphanRemoval = true)
    @OrderBy("position")
    private List<Section> sections = new ArrayList<>();

    protected Venue() {
    }

    public Venue(String name, String city, String address, Instant createdAt) {
        this.name = name;
        this.city = city;
        this.address = address;
        this.createdAt = createdAt;
    }

    /**
     * Adds a section and generates its seats. Sections are stacked front to
     * back in the order they're added: the first row of a new section is drawn
     * just below the last row of the previous one.
     */
    public Section addSection(String sectionName, List<String> rowLabels, int seatsPerRow) {
        int firstRowY = sections.stream().mapToInt(Section::rowCount).sum();
        Section section = new Section(this, sectionName, sections.size(), rowLabels, seatsPerRow, firstRowY);
        sections.add(section);
        return section;
    }

    public int totalSeats() {
        return sections.stream().mapToInt(section -> section.getSeats().size()).sum();
    }

    public UUID getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public String getCity() {
        return city;
    }

    public String getAddress() {
        return address;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public List<Section> getSections() {
        return Collections.unmodifiableList(sections);
    }
}
