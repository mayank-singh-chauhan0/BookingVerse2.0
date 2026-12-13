package dev.flashseat.inventory.seat.service;

import java.util.Arrays;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import dev.flashseat.common.event.ShowCreated;
import dev.flashseat.inventory.seat.repository.SaleWindowRepository;

/**
 * Creates the bookable seats of a new show (one show_seat row per seat).
 *
 * <p><b>Idempotent by design.</b> Kafka delivers "at least once": after a crash
 * or a rebalance the same show.created message can arrive twice. ON CONFLICT
 * DO NOTHING makes the second delivery insert nothing, so we don't need an
 * inbox table here: the primary key (show_id, seat_id) is the deduplication.
 * (Stage 3 adds an inbox table for consumers whose effects can't be made
 * idempotent this simply.)
 *
 * <p>Plain JDBC batch instead of JPA {@code saveAll}: 500 rows go to Postgres
 * in one round trip, and JPA has no ON CONFLICT.
 */
@Service
public class ShowSeatInitializer {

    private static final Logger log = LoggerFactory.getLogger(ShowSeatInitializer.class);

    private static final String INSERT_SEAT = """
            INSERT INTO show_seat (show_id, seat_id, section_id, section_name, row_label, seat_number,
                                   x, y, price_paise, status, version)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'AVAILABLE', 0)
            ON CONFLICT (show_id, seat_id) DO NOTHING
            """;

    private final JdbcTemplate jdbcTemplate;
    private final SaleWindowRepository saleWindowRepository;

    public ShowSeatInitializer(JdbcTemplate jdbcTemplate, SaleWindowRepository saleWindowRepository) {
        this.jdbcTemplate = jdbcTemplate;
        this.saleWindowRepository = saleWindowRepository;
    }

    /**
     * One transaction for the whole show: either every seat row (and the sale
     * window) is created or nothing is, so a crash halfway can't leave a show
     * with half its seats.
     *
     * @return how many rows were actually inserted (0 for a duplicate message)
     */
    @Transactional
    public int createSeats(ShowCreated show) {
        // Remember when the sale is open: holds outside it are refused (Stage 3)
        saleWindowRepository.save(show.showId(), show.saleOpensAt(), show.saleClosesAt());
        int[][] results = jdbcTemplate.batchUpdate(INSERT_SEAT, show.seats(), 500, (ps, seat) -> {
            ps.setObject(1, show.showId());
            ps.setObject(2, seat.seatId());
            ps.setObject(3, seat.sectionId());
            ps.setString(4, seat.sectionName());
            ps.setString(5, seat.rowLabel());
            ps.setInt(6, seat.seatNumber());
            ps.setInt(7, seat.x());
            ps.setInt(8, seat.y());
            ps.setLong(9, seat.pricePaise());
        });
        int inserted = Arrays.stream(results).flatMapToInt(Arrays::stream).sum();
        log.info("Show {}: {} of {} seats created ({} already existed)", show.showId(), inserted,
                show.seats().size(), show.seats().size() - inserted);
        return inserted;
    }
}
