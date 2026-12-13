package dev.flashseat.catalog.show.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;

/**
 * Price of one section for one show (a row of {@code show_price}).
 *
 * <p>An {@code @Embeddable} value, not an entity: it has no identity or
 * lifecycle of its own and only exists as part of a {@link Show}. Java records
 * work as JPA embeddables since JPA 3.2 / Hibernate 6.2+.
 *
 * @param pricePaise price in paise (₹250.00 = 25000), never a floating point number
 */
@Embeddable
public record ShowPrice(
        @Column(name = "section_id", nullable = false) UUID sectionId,
        @Column(name = "price_paise", nullable = false) long pricePaise) {
}
