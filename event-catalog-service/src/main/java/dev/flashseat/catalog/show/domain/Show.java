package dev.flashseat.catalog.show.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

import dev.flashseat.catalog.event.domain.Event;
import dev.flashseat.catalog.venue.domain.Venue;

/** One performance of an event at a venue, with its sale window and prices. */
@Entity
@Table(name = "show")
public class Show {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "event_id")
    private Event event;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "venue_id")
    private Venue venue;

    @Column(name = "starts_at", nullable = false)
    private Instant startsAt;

    @Column(name = "sale_opens_at", nullable = false)
    private Instant saleOpensAt;

    @Column(name = "sale_closes_at", nullable = false)
    private Instant saleClosesAt;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private ShowStatus status;

    @Column(name = "high_demand", nullable = false)
    private boolean highDemand;

    /** Waiting room admission speed (Stage 5). Null for normal shows. */
    @Column(name = "admit_rate_per_sec")
    private Integer admitRatePerSec;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @ElementCollection(fetch = FetchType.LAZY)
    @CollectionTable(name = "show_price", joinColumns = @JoinColumn(name = "show_id"))
    private List<ShowPrice> prices = new ArrayList<>();

    protected Show() {
    }

    public Show(Event event, Venue venue, Instant startsAt, Instant saleOpensAt, Instant saleClosesAt,
                boolean highDemand, Integer admitRatePerSec, List<ShowPrice> prices, Instant createdAt) {
        this.event = event;
        this.venue = venue;
        this.startsAt = startsAt;
        this.saleOpensAt = saleOpensAt;
        this.saleClosesAt = saleClosesAt;
        this.status = ShowStatus.SCHEDULED;
        this.highDemand = highDemand;
        this.admitRatePerSec = admitRatePerSec;
        this.prices = new ArrayList<>(prices);
        this.createdAt = createdAt;
    }

    public Optional<Long> priceOf(UUID sectionId) {
        return prices.stream()
                .filter(price -> price.sectionId().equals(sectionId))
                .map(ShowPrice::pricePaise)
                .findFirst();
    }

    public UUID getId() {
        return id;
    }

    public Event getEvent() {
        return event;
    }

    public Venue getVenue() {
        return venue;
    }

    public Instant getStartsAt() {
        return startsAt;
    }

    public Instant getSaleOpensAt() {
        return saleOpensAt;
    }

    public Instant getSaleClosesAt() {
        return saleClosesAt;
    }

    public ShowStatus getStatus() {
        return status;
    }

    public boolean isHighDemand() {
        return highDemand;
    }

    public Integer getAdmitRatePerSec() {
        return admitRatePerSec;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public List<ShowPrice> getPrices() {
        return Collections.unmodifiableList(prices);
    }
}
