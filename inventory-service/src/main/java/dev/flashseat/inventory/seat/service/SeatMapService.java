package dev.flashseat.inventory.seat.service;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import dev.flashseat.common.error.ResourceNotFoundException;
import dev.flashseat.inventory.seat.api.dto.SeatMapResponse;
import dev.flashseat.inventory.seat.api.dto.SeatMapResponse.SeatView;
import dev.flashseat.inventory.seat.domain.SeatStatus;
import dev.flashseat.inventory.seat.repository.ShowSeatRepository;

/**
 * Builds the seat map from the database (the source of truth).
 *
 * <p>Requests go through {@link SeatMapCache}, which sits in FRONT of this class
 * and not inside {@link #seatMap}: {@code @Transactional} takes a database
 * connection before the method body runs, so a cache hit in here would still
 * occupy one.
 */
@Service
public class SeatMapService {

    private final ShowSeatRepository showSeatRepository;
    private final Clock clock;

    public SeatMapService(ShowSeatRepository showSeatRepository, Clock clock) {
        this.showSeatRepository = showSeatRepository;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public SeatMapResponse seatMap(UUID showId) {
        Instant now = clock.instant();
        List<SeatView> seats = showSeatRepository.findByIdShowIdOrderByYAscXAsc(showId).stream()
                .map(seat -> new SeatView(seat.getId().seatId(), seat.getSectionId(), seat.getSectionName(),
                        seat.getRowLabel(), seat.getSeatNumber(), seat.getX(), seat.getY(), seat.getPricePaise(),
                        seat.effectiveStatus(now)))
                .toList();
        if (seats.isEmpty()) {
            // Unknown show, or show.created hasn't been processed yet
            throw new ResourceNotFoundException("Show", showId);
        }
        Map<SeatStatus, Long> counts = seats.stream()
                .collect(Collectors.groupingBy(SeatView::status, Collectors.counting()));
        Function<SeatStatus, Long> count = status -> counts.getOrDefault(status, 0L);
        return new SeatMapResponse(showId, count.apply(SeatStatus.AVAILABLE), count.apply(SeatStatus.HELD),
                count.apply(SeatStatus.BOOKED), seats);
    }
}
