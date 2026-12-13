-- ---------------------------------------------------------------------------
-- Stage 4: refunds of confirmed bookings, and Idempotency-Key support.
-- ---------------------------------------------------------------------------

-- A CHECK constraint can't be altered in place: drop it and add the new list.
-- (Flyway runs each migration in a transaction, so nobody sees the table
-- without its constraint.)
ALTER TABLE booking DROP CONSTRAINT chk_booking_status;
ALTER TABLE booking ADD CONSTRAINT chk_booking_status CHECK (status IN (
    'PENDING', 'SEATS_HELD', 'PAYMENT_PENDING', 'CONFIRMING', 'CONFIRMED',
    'REFUND_PENDING', 'REFUNDED', 'FAILED', 'CANCELLED', 'EXPIRED'));

-- One row per (user, Idempotency-Key) a client sent us.
--   request_hash: SHA-256 of "operation + body". The same key with a DIFFERENT
--                 request is a client bug and gets 422, not a silent replay.
--   response:     the JSON we answered the first time; a retry gets exactly it.
--                 NULL only inside the first request's own transaction.
-- The key is scoped per user: two users picking the same UUID can't collide,
-- and nobody can read another user's stored response by guessing a key.
CREATE TABLE idempotency_key (
    user_id       VARCHAR(64)  NOT NULL,
    idem_key      UUID         NOT NULL,
    request_hash  CHAR(64)     NOT NULL,
    response      JSONB,
    created_at    TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (user_id, idem_key)
);

-- For the cleanup job (keys are kept for 24 hours)
CREATE INDEX idx_idempotency_key_created ON idempotency_key (created_at);
