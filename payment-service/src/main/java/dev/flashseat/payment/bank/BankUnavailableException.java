package dev.flashseat.payment.bank;

/**
 * The bank answered with a 5xx. The outcome of our request is UNKNOWN: it may
 * or may not have been carried out. Retried, and counted by the circuit breaker.
 */
public class BankUnavailableException extends RuntimeException {

    public BankUnavailableException(String message) {
        super(message);
    }
}
