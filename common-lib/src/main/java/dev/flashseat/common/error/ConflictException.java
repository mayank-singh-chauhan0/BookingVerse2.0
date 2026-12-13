package dev.flashseat.common.error;

import org.springframework.http.HttpStatus;

/**
 * 409: the request is valid, but conflicts with the current state.
 * Example: trying to hold seats that someone else already holds.
 */
public class ConflictException extends FlashSeatException {

    public ConflictException(String type, String title, String detail) {
        super(HttpStatus.CONFLICT, type, title, detail);
    }
}
