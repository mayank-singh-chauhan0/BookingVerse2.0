package dev.flashseat.catalog.show.domain;

/**
 * Lifecycle of a show. "On sale" is not a status: it's derived from the sale
 * window (saleOpensAt..saleClosesAt), so no scheduled job has to flip a flag
 * at exactly the right second. CANCELLED arrives with show.updated later.
 */
public enum ShowStatus {
    SCHEDULED, CANCELLED
}
