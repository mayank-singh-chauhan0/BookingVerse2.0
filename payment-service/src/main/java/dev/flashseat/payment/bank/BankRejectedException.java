package dev.flashseat.payment.bank;

/**
 * The bank refused the request itself (a 4xx other than "declined"): nothing
 * was done, and sending the same request again would be refused again.
 * Never retried, and doesn't count against the circuit breaker (the bank is healthy).
 */
public class BankRejectedException extends RuntimeException {

    public BankRejectedException(String message) {
        super(message);
    }
}
