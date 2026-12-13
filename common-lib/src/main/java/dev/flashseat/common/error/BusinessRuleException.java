package dev.flashseat.common.error;

import org.springframework.http.HttpStatus;

/**
 * 422: the request is well-formed, but breaks a business rule.
 * Example: booking more than 6 seats, or booking a show whose sale has closed.
 */
public class BusinessRuleException extends FlashSeatException {

    public BusinessRuleException(String type, String title, String detail) {
        super(HttpStatus.valueOf(422), type, title, detail); // 422 Unprocessable Content
    }
}
