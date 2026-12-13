-- ---------------------------------------------------------------------------
-- Payments, refunds and the double-entry ledger.
-- ---------------------------------------------------------------------------

CREATE TABLE payment (
    id               UUID         PRIMARY KEY,          -- also the bank's idempotency key for the charge
    booking_id       UUID         NOT NULL UNIQUE,      -- one payment per booking, guaranteed by the database
    user_id          VARCHAR(64)  NOT NULL,
    amount_paise     BIGINT       NOT NULL CHECK (amount_paise > 0),
    card_token       VARCHAR(32)  NOT NULL,
    status           VARCHAR(20)  NOT NULL CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED', 'REFUNDED')),
    bank_charge_id   VARCHAR(64),
    failure_reason   VARCHAR(255),
    attempts         INT          NOT NULL DEFAULT 0,
    last_error       VARCHAR(500),
    next_attempt_at  TIMESTAMPTZ,
    created_at       TIMESTAMPTZ  NOT NULL,
    updated_at       TIMESTAMPTZ  NOT NULL,
    version          BIGINT       NOT NULL DEFAULT 0
);
-- The reconciler's query: "PENDING payments due for another look". Partial = tiny.
CREATE INDEX idx_payment_due ON payment (next_attempt_at) WHERE status = 'PENDING';

CREATE TABLE refund (
    id               UUID         PRIMARY KEY,          -- the bank's idempotency key for the refund
    payment_id       UUID         NOT NULL UNIQUE REFERENCES payment (id),   -- full refunds: at most one
    amount_paise     BIGINT       NOT NULL CHECK (amount_paise > 0),
    reason           VARCHAR(100) NOT NULL,
    status           VARCHAR(20)  NOT NULL CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED')),
    bank_refund_id   VARCHAR(64),
    attempts         INT          NOT NULL DEFAULT 0,
    last_error       VARCHAR(500),
    next_attempt_at  TIMESTAMPTZ,
    created_at       TIMESTAMPTZ  NOT NULL,
    updated_at       TIMESTAMPTZ  NOT NULL,
    version          BIGINT       NOT NULL DEFAULT 0
);
CREATE INDEX idx_refund_due ON refund (next_attempt_at) WHERE status = 'PENDING';

-- Append-only: the application never UPDATEs or DELETEs these rows.
CREATE TABLE ledger_entry (
    id            BIGSERIAL    PRIMARY KEY,
    payment_id    UUID         NOT NULL REFERENCES payment (id),
    account       VARCHAR(20)  NOT NULL CHECK (account IN ('BANK', 'TICKET_SALES')),
    direction     VARCHAR(6)   NOT NULL CHECK (direction IN ('DEBIT', 'CREDIT')),
    amount_paise  BIGINT       NOT NULL CHECK (amount_paise > 0),
    description   VARCHAR(255) NOT NULL,
    created_at    TIMESTAMPTZ  NOT NULL
);
CREATE INDEX idx_ledger_payment ON ledger_entry (payment_id);
