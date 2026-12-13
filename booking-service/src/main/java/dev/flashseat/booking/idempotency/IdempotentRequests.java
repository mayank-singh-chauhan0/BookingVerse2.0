package dev.flashseat.booking.idempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import dev.flashseat.common.error.BusinessRuleException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Makes a POST safe to retry. The client sends an {@code Idempotency-Key}
 * (a UUID it generates once per user action) and may resend the SAME request
 * with the SAME key as often as it likes (timeout, flaky mobile network,
 * double click): the action runs once, and every retry gets the first answer.
 *
 * <p><b>How: one database transaction around everything.</b>
 * <ol>
 *   <li>{@code INSERT ... ON CONFLICT DO NOTHING} the key with an empty response.</li>
 *   <li>Inserted (1 row)? We're first: run the action (it joins this transaction)
 *       and store its response in the same row. Commit.</li>
 *   <li>Not inserted (0 rows)? The key is known: compare the request fingerprint
 *       (422 if it differs) and return the stored response.</li>
 * </ol>
 *
 * <p><b>Why this handles two retries arriving at the same moment:</b> the second
 * INSERT hits the primary key of a row the first transaction hasn't committed
 * yet, and Postgres makes it WAIT for that transaction. If the first commits,
 * the second gets "0 rows" and replays the stored response. If the first fails
 * and rolls back, the key row disappears with it, so the second INSERT succeeds
 * and the action runs normally. No "in progress" state, no Redis, no lock
 * timeouts to tune: the database does it.
 *
 * <p><b>Errors are not stored.</b> A 404/409/422 throws, the transaction rolls
 * back, and the key is free again: retrying after fixing the problem works.
 * (Stripe stores errors too; for our flows "retry may succeed later", e.g. the
 * booking becomes payable, is the more useful behaviour.)
 *
 * <p>The cost: the row lock is held while the action runs. Our actions are
 * short local transactions (no calls to other services), so that's fine.
 */
@Component
public class IdempotentRequests {

    private final JdbcClient jdbc;
    private final TransactionTemplate transactionTemplate;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public IdempotentRequests(JdbcClient jdbc, TransactionTemplate transactionTemplate, JsonMapper jsonMapper,
                              Clock clock) {
        this.jdbc = jdbc;
        this.transactionTemplate = transactionTemplate;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    /** The answer plus whether it was replayed (the controller then sets {@code Idempotent-Replayed: true}). */
    public record Result<T>(T body, boolean replayed) {
    }

    /**
     * @param userId    keys are per user
     * @param key       the client's Idempotency-Key
     * @param operation what is being done, e.g. "POST /api/bookings": the same key
     *                  must not be reused for a different endpoint either
     * @param request   the request body (or null); part of the fingerprint
     * @param type      the response type, to read a stored response back
     * @param action    the real work; runs at most once per key
     */
    public <T> Result<T> execute(String userId, UUID key, String operation, Object request, Class<T> type,
                                 Supplier<T> action) {
        String fingerprint = fingerprint(operation, request);
        return transactionTemplate.execute(tx -> {
            int inserted = jdbc.sql("""
                            INSERT INTO idempotency_key (user_id, idem_key, request_hash, created_at)
                            VALUES (:userId, :key, :hash, :now)
                            ON CONFLICT (user_id, idem_key) DO NOTHING
                            """)
                    .param("userId", userId)
                    .param("key", key)
                    .param("hash", fingerprint)
                    .param("now", Timestamp.from(clock.instant()))
                    .update();

            if (inserted == 1) {
                T response = action.get();
                jdbc.sql("UPDATE idempotency_key SET response = CAST(:response AS jsonb) "
                                + "WHERE user_id = :userId AND idem_key = :key")
                        .param("response", jsonMapper.writeValueAsString(response))
                        .param("userId", userId)
                        .param("key", key)
                        .update();
                return new Result<>(response, false);
            }
            return replay(userId, key, fingerprint, type);
        });
    }

    private <T> Result<T> replay(String userId, UUID key, String fingerprint, Class<T> type) {
        StoredRequest stored = jdbc.sql("SELECT request_hash, response::text AS response FROM idempotency_key "
                        + "WHERE user_id = :userId AND idem_key = :key")
                .param("userId", userId)
                .param("key", key)
                .query(StoredRequest.class)
                .single();
        if (!stored.requestHash().equals(fingerprint)) {
            throw new BusinessRuleException("idempotency-key-reused", "Idempotency-Key reused",
                    "This Idempotency-Key was already used for a different request. "
                            + "Use a new key for every new action.");
        }
        // response can't be NULL here: we waited for the first transaction to commit,
        // and it always stores the response before committing.
        T body = Optional.ofNullable(stored.response())
                .map(json -> jsonMapper.readValue(json, type))
                .orElseThrow(() -> new IllegalStateException("Idempotency key without a response: " + key));
        return new Result<>(body, true);
    }

    /** SHA-256 of operation + request JSON, as 64 hex characters. */
    private String fingerprint(String operation, Object request) {
        String canonical = operation + "\n" + (request == null ? "" : jsonMapper.writeValueAsString(request));
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every JVM has SHA-256", e);
        }
    }

    private record StoredRequest(String requestHash, String response) {
    }
}
