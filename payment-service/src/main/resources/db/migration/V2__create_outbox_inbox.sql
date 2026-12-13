-- ---------------------------------------------------------------------------
-- Transactional outbox + inbox (see common-lib OutboxWriter, OutboxRelay, Inbox).
-- Identical in every service that sends and receives saga events.
-- ---------------------------------------------------------------------------

-- Events waiting to be sent to Kafka, written in the same transaction as the
-- business change that caused them.
CREATE TABLE outbox_event (
    id            BIGSERIAL    PRIMARY KEY,        -- insertion order = sending order
    event_id      UUID         NOT NULL UNIQUE,    -- = envelope eventId, used by consumers to deduplicate
    topic         VARCHAR(100) NOT NULL,
    message_key   VARCHAR(100) NOT NULL,
    event_type    VARCHAR(100) NOT NULL,
    payload       JSONB        NOT NULL,
    created_at    TIMESTAMPTZ  NOT NULL,
    published_at  TIMESTAMPTZ                      -- NULL = not yet confirmed by Kafka
);
CREATE INDEX idx_outbox_unpublished ON outbox_event (id) WHERE published_at IS NULL;

-- Events this service has already processed. The primary key IS the
-- deduplication: inserting the same (event_id, consumer) twice is impossible.
CREATE TABLE processed_event (
    event_id      UUID         NOT NULL,
    consumer      VARCHAR(100) NOT NULL,
    processed_at  TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (event_id, consumer)
);
