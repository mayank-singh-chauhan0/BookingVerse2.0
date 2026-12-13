package dev.flashseat.waitingroom.queue;

import java.time.Instant;
import java.util.UUID;

/**
 * Where a user stands in a show's waiting room. Returned by every endpoint and
 * pushed over SSE, so the client always has one shape to render.
 *
 * @param state                 see {@link State}
 * @param position              1 = next in line; only while WAITING
 * @param queueSize             how many people are waiting in total
 * @param estimatedWaitSeconds  rough: position / rate, plus the time until the sale opens
 * @param saleOpensAt           admission starts at this time
 * @param admissionToken        only when ADMITTED: send it as X-Admission-Token with POST /api/bookings
 * @param admissionExpiresAt    only when ADMITTED: after this, rejoin the queue
 */
public record QueueStatus(UUID showId, State state, Long position, long queueSize, Long estimatedWaitSeconds,
                          Instant saleOpensAt, String admissionToken, Instant admissionExpiresAt) {

    public enum State {
        /** Not a high-demand show: book directly, no token needed. */
        NOT_REQUIRED,
        /** High-demand show, but this user hasn't joined (or left). */
        NOT_IN_QUEUE,
        /** In line. */
        WAITING,
        /** Your turn: the token is in the response. */
        ADMITTED
    }

    static QueueStatus notRequired(UUID showId) {
        return new QueueStatus(showId, State.NOT_REQUIRED, null, 0, null, null, null, null);
    }

    /** No more updates will come: the SSE stream can end. */
    public boolean isFinal() {
        return state == State.ADMITTED || state == State.NOT_REQUIRED;
    }
}
