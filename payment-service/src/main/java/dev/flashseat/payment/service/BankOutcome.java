package dev.flashseat.payment.service;

/**
 * What a conversation with the bank told us. Exactly three possibilities, and
 * the whole service is built around not confusing the last one with the second.
 */
public sealed interface BankOutcome {

    /** The bank confirms the money moved. */
    record Done(String bankId) implements BankOutcome {
    }

    /** The bank confirms NOTHING happened (declined, refused, or no charge exists). Safe to report as failed. */
    record NotDone(String reason) implements BankOutcome {
    }

    /** We don't know (timeout, 5xx, circuit breaker open). NEVER report as failed: find out later. */
    record Unknown(String error) implements BankOutcome {
    }
}
