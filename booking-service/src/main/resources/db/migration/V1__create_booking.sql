-- ---------------------------------------------------------------------------
-- Bookings and their seats, plus an audit trail of every status change.
-- ---------------------------------------------------------------------------

CREATE TABLE booking (
    id               UUID         PRIMARY KEY,
    user_id          VARCHAR(64)  NOT NULL,     -- Keycloak "sub" of the customer
    show_id          UUID         NOT NULL,     -- lives in catalog/inventory: no FK across services
    status           VARCHAR(20)  NOT NULL,
    total_paise      BIGINT,                    -- unknown until inventory replies with the prices
    hold_expires_at  TIMESTAMPTZ,               -- from seats.held; the saga's deadline
    payment_id       VARCHAR(64),               -- from payment.succeeded; needed for refunds
    failure_reason   VARCHAR(255),
    created_at       TIMESTAMPTZ  NOT NULL,
    updated_at       TIMESTAMPTZ  NOT NULL,
    version          BIGINT       NOT NULL DEFAULT 0,   -- JPA @Version: optimistic locking
    CONSTRAINT chk_booking_status CHECK (status IN ('PENDING', 'SEATS_HELD', 'PAYMENT_PENDING', 'CONFIRMING',
                                                    'CONFIRMED', 'FAILED', 'CANCELLED', 'EXPIRED')),
    CONSTRAINT chk_booking_total CHECK (total_paise IS NULL OR total_paise >= 0)
);

-- "My bookings", newest first
CREATE INDEX idx_booking_user ON booking (user_id, created_at DESC);

-- For the timeout sweeper. PARTIAL indexes: they only contain the few bookings
-- in these states (most bookings are finished), so they stay tiny and fast.
CREATE INDEX idx_booking_hold_expiry ON booking (hold_expires_at)
    WHERE status IN ('SEATS_HELD', 'PAYMENT_PENDING');
CREATE INDEX idx_booking_pending ON booking (created_at) WHERE status = 'PENDING';

CREATE TABLE booking_item (
    booking_id   UUID    NOT NULL REFERENCES booking (id),
    seat_id      UUID    NOT NULL,
    price_paise  BIGINT,                         -- filled in from seats.held
    PRIMARY KEY (booking_id, seat_id)
);

-- Audit trail: every transition, with why. Invaluable when a customer asks
-- "why was I charged and refunded?".
CREATE TABLE booking_history (
    id           BIGSERIAL    PRIMARY KEY,
    booking_id   UUID         NOT NULL REFERENCES booking (id),
    from_status  VARCHAR(20),                    -- NULL for the creation
    to_status    VARCHAR(20)  NOT NULL,
    reason       VARCHAR(255),
    at           TIMESTAMPTZ  NOT NULL
);
CREATE INDEX idx_booking_history_booking ON booking_history (booking_id);
