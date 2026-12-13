-- ---------------------------------------------------------------------------
-- Transactional outbox (see common-lib OutboxWriter / OutboxRelay).
-- show.created is written here in the SAME transaction as the show, then a
-- relay copies it to Kafka. Replaces Stage 2's "send after commit", which
-- could lose the event if the service crashed right after the commit.
-- (Catalog consumes no events, so it needs no processed_event table.)
-- ---------------------------------------------------------------------------
CREATE TABLE outbox_event (
    id            BIGSERIAL    PRIMARY KEY,        -- insertion order = sending order
    event_id      UUID         NOT NULL UNIQUE,    -- = envelope eventId, used by consumers to deduplicate
    topic         VARCHAR(100) NOT NULL,
    message_key   VARCHAR(100) NOT NULL,
    event_type    VARCHAR(100) NOT NULL,
    payload       JSONB        NOT NULL,           -- the whole envelope; JSONB so you can query it in psql
    created_at    TIMESTAMPTZ  NOT NULL,
    published_at  TIMESTAMPTZ                      -- NULL = not yet confirmed by Kafka
);

-- The relay only ever looks for unpublished rows: a partial index keeps that
-- lookup instant no matter how many published rows are waiting for cleanup.
CREATE INDEX idx_outbox_unpublished ON outbox_event (id) WHERE published_at IS NULL;
