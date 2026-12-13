package dev.flashseat.common.error;

import org.springframework.http.HttpStatus;

/**
 * 403: the user is logged in and has the right role, but may not touch THIS
 * resource. Example: organizer A adding a show to organizer B's event.
 *
 * <p>Role checks ("is this an ORGANIZER?") live in each service's SecurityConfig.
 * Ownership checks need data from the database, so they happen in the service
 * layer and throw this.
 */
public class ForbiddenException extends FlashSeatException {

    public ForbiddenException(String type, String title, String detail) {
        super(HttpStatus.FORBIDDEN, type, title, detail);
    }
}
