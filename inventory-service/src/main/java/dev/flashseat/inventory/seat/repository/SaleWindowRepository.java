package dev.flashseat.inventory.seat.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * When each show's sale is open (table {@code show_sale_window}, filled from show.created).
 *
 * <p>Plain JDBC: two tiny statements don't justify a JPA entity.
 */
@Repository
public class SaleWindowRepository {

    /** The sale is open for {@code [opensAt, closesAt)}. */
    public record SaleWindow(Instant opensAt, Instant closesAt) {

        public boolean notOpenYet(Instant now) {
            return now.isBefore(opensAt);
        }

        public boolean closed(Instant now) {
            return !now.isBefore(closesAt);
        }
    }

    private final JdbcTemplate jdbcTemplate;

    public SaleWindowRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** Idempotent, like the seat rows: a redelivered show.created changes nothing. */
    public void save(UUID showId, Instant opensAt, Instant closesAt) {
        jdbcTemplate.update("""
                INSERT INTO show_sale_window (show_id, sale_opens_at, sale_closes_at)
                VALUES (?, ?, ?)
                ON CONFLICT (show_id) DO NOTHING
                """, showId, Timestamp.from(opensAt), Timestamp.from(closesAt));
    }

    public Optional<SaleWindow> find(UUID showId) {
        return jdbcTemplate.query(
                "SELECT sale_opens_at, sale_closes_at FROM show_sale_window WHERE show_id = ?",
                (rs, rowNum) -> new SaleWindow(rs.getTimestamp(1).toInstant(), rs.getTimestamp(2).toInstant()),
                showId).stream().findFirst();
    }
}
