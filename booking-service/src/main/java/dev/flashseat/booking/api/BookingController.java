package dev.flashseat.booking.api;

import java.net.URI;
import java.util.UUID;

import jakarta.validation.Valid;

import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import dev.flashseat.booking.api.dto.BookingPage;
import dev.flashseat.booking.api.dto.BookingResponse;
import dev.flashseat.booking.api.dto.CreateBookingRequest;
import dev.flashseat.booking.api.dto.PayRequest;
import dev.flashseat.booking.idempotency.IdempotentRequests;
import dev.flashseat.booking.idempotency.IdempotentRequests.Result;
import dev.flashseat.booking.service.BookingService;
import dev.flashseat.common.security.CurrentUser;

/**
 * Booking API. Commands answer <b>202 Accepted</b>, not 200/201: the request
 * has been recorded, but the outcome (seats held? payment done?) is decided
 * later by other services. The client follows the Location header and polls
 * GET /api/bookings/{id} (Stage 5 adds live updates over SSE).
 *
 * <p>The two POSTs that create something (a booking, a payment) require an
 * {@code Idempotency-Key} header: see {@link IdempotentRequests}. A missing
 * or non-UUID key is a 400. Cancel needs no key: it is naturally idempotent
 * (cancelling twice gives the same result).
 */
@RestController
@RequestMapping("/api/bookings")
public class BookingController {

    static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    static final String REPLAYED = "Idempotent-Replayed";

    private final BookingService bookingService;
    private final IdempotentRequests idempotentRequests;

    public BookingController(BookingService bookingService, IdempotentRequests idempotentRequests) {
        this.bookingService = bookingService;
        this.idempotentRequests = idempotentRequests;
    }

    @PostMapping
    public ResponseEntity<BookingResponse> create(@RequestHeader(IDEMPOTENCY_KEY) UUID idempotencyKey,
                                                  @Valid @RequestBody CreateBookingRequest request,
                                                  JwtAuthenticationToken authentication) {
        CurrentUser user = CurrentUser.from(authentication);
        Result<BookingResponse> result = idempotentRequests.execute(user.userId(), idempotencyKey,
                "POST /api/bookings", request, BookingResponse.class,
                () -> bookingService.create(request, user));
        return ResponseEntity.accepted()
                .location(URI.create("/api/bookings/" + result.body().id()))
                .header(REPLAYED, String.valueOf(result.replayed()))
                .body(result.body());
    }

    /** Literal paths win over {id} in Spring's matching, so /me never reaches get(). */
    @GetMapping("/me")
    public BookingPage mine(@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
                            JwtAuthenticationToken authentication) {
        return bookingService.mine(CurrentUser.from(authentication), page, size);
    }

    @GetMapping("/{id}")
    public BookingResponse get(@PathVariable UUID id, JwtAuthenticationToken authentication) {
        return bookingService.get(id, CurrentUser.from(authentication));
    }

    @PostMapping("/{id}/pay")
    public ResponseEntity<BookingResponse> pay(@PathVariable UUID id,
                                               @RequestHeader(IDEMPOTENCY_KEY) UUID idempotencyKey,
                                               @Valid @RequestBody PayRequest request,
                                               JwtAuthenticationToken authentication) {
        CurrentUser user = CurrentUser.from(authentication);
        // The booking id is part of the operation: the same key on another booking is a different request
        Result<BookingResponse> result = idempotentRequests.execute(user.userId(), idempotencyKey,
                "POST /api/bookings/" + id + "/pay", request, BookingResponse.class,
                () -> bookingService.pay(id, request.cardToken(), user));
        return ResponseEntity.accepted()
                .header(REPLAYED, String.valueOf(result.replayed()))
                .body(result.body());
    }

    @PostMapping("/{id}/cancel")
    public BookingResponse cancel(@PathVariable UUID id, JwtAuthenticationToken authentication) {
        return bookingService.cancel(id, CurrentUser.from(authentication));
    }
}
