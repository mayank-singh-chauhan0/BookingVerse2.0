package dev.flashseat.booking.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

/**
 * Body of POST /api/bookings/{id}/pay.
 *
 * @param cardToken which card to charge. With a real provider this would be
 *                  an opaque token from its JavaScript widget (the card number
 *                  never touches our servers: that keeps us out of most PCI
 *                  scope). Our mock bank uses its test card numbers as tokens,
 *                  e.g. "4111 1111 1111 1111"; spaces are allowed.
 */
public record PayRequest(
        @NotBlank
        @Pattern(regexp = "[0-9 ]{12,23}", message = "must be 12-19 digits, spaces allowed")
        String cardToken) {
}
