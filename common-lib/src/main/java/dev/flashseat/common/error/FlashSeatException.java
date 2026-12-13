package dev.flashseat.common.error;

import org.springframework.http.HttpStatus;

/**
 * Base class for every business error in FlashSeat.
 *
 * <p>Each subclass decides two things:
 * <ul>
 *   <li>the HTTP status the client receives</li>
 *   <li>a short, stable error "type" slug (for example {@code seats-unavailable})
 *       that clients can switch on, instead of parsing the human-readable message</li>
 * </ul>
 * {@link GlobalExceptionHandler} turns these into RFC 7807 Problem Details responses.
 */
public abstract class FlashSeatException extends RuntimeException {

    private final HttpStatus status;
    private final String type;
    private final String title;

    protected FlashSeatException(HttpStatus status, String type, String title, String detail) {
        super(detail);
        this.status = status;
        this.type = type;
        this.title = title;
    }

    public HttpStatus getStatus() {
        return status;
    }

    /** Stable machine-readable slug, e.g. "seats-unavailable". */
    public String getType() {
        return type;
    }

    /** Short human-readable summary, e.g. "Seats unavailable". */
    public String getTitle() {
        return title;
    }
}
