package dev.flashseat.booking.api.dto;

import java.util.List;

import org.springframework.data.domain.Page;

import dev.flashseat.booking.domain.Booking;

/**
 * One page of "my bookings". Our own small record instead of returning Spring
 * Data's {@code Page}: Page's JSON shape is an implementation detail Spring
 * warns against exposing, and this one is stable and obvious.
 */
public record BookingPage(List<BookingResponse> items, int page, int size, long totalItems, int totalPages) {

    public static BookingPage from(Page<Booking> page) {
        return new BookingPage(page.map(BookingResponse::from).getContent(), page.getNumber(), page.getSize(),
                page.getTotalElements(), page.getTotalPages());
    }
}
