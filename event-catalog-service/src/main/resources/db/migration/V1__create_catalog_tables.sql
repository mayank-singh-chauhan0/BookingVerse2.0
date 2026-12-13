-- ---------------------------------------------------------------------------
-- catalog_db schema, version 1.
--
-- Flyway runs each V<n>__*.sql file once, in order, and records it in the
-- flyway_schema_history table. NEVER edit a migration that has already run
-- anywhere: add V2__... instead. (Flyway checksums old files and refuses to
-- start if one has changed.)
-- ---------------------------------------------------------------------------

CREATE TABLE venue (
    id          UUID PRIMARY KEY,
    name        VARCHAR(200) NOT NULL,
    city        VARCHAR(100) NOT NULL,
    address     VARCHAR(500),
    created_at  TIMESTAMPTZ  NOT NULL
);

-- A price zone inside a venue, e.g. "Silver", "Gold", "Recliner"
CREATE TABLE section (
    id        UUID PRIMARY KEY,
    venue_id  UUID         NOT NULL REFERENCES venue (id),
    name      VARCHAR(100) NOT NULL,
    position  INT          NOT NULL,      -- display order, front to back
    UNIQUE (venue_id, name)
);
CREATE INDEX idx_section_venue ON section (venue_id);

-- A physical seat. x/y = grid position, used by the frontend to draw the seat map.
CREATE TABLE seat (
    id           UUID PRIMARY KEY,
    section_id   UUID       NOT NULL REFERENCES section (id),
    row_label    VARCHAR(5) NOT NULL,
    seat_number  INT        NOT NULL,
    x            INT        NOT NULL,
    y            INT        NOT NULL,
    UNIQUE (section_id, row_label, seat_number)
);
CREATE INDEX idx_seat_section ON seat (section_id);

CREATE TABLE event (
    id            UUID PRIMARY KEY,
    title         VARCHAR(200) NOT NULL,
    description   TEXT,
    category      VARCHAR(20)  NOT NULL,   -- MOVIE | CONCERT | COMEDY | SPORTS | THEATRE
    organizer_id  VARCHAR(100) NOT NULL,   -- Keycloak user id ("sub" claim) of the owner
    poster_url    VARCHAR(500),
    created_at    TIMESTAMPTZ  NOT NULL
);
CREATE INDEX idx_event_category ON event (category);

-- One screening/performance of an event at a venue
CREATE TABLE show (
    id                  UUID PRIMARY KEY,
    event_id            UUID        NOT NULL REFERENCES event (id),
    venue_id            UUID        NOT NULL REFERENCES venue (id),
    starts_at           TIMESTAMPTZ NOT NULL,
    sale_opens_at       TIMESTAMPTZ NOT NULL,
    sale_closes_at      TIMESTAMPTZ NOT NULL,
    status              VARCHAR(16) NOT NULL,     -- SCHEDULED | CANCELLED
    high_demand         BOOLEAN     NOT NULL DEFAULT FALSE,
    admit_rate_per_sec  INT,                      -- waiting room speed (Stage 5), only if high_demand
    created_at          TIMESTAMPTZ NOT NULL,
    -- The database double-checks the rules the service already validates
    CONSTRAINT chk_show_sale_window CHECK (sale_opens_at < sale_closes_at AND sale_closes_at <= starts_at)
);
CREATE INDEX idx_show_event ON show (event_id);
CREATE INDEX idx_show_venue ON show (venue_id);

-- Price of each section for one show. Money is stored as whole paise (BIGINT),
-- never as floating point: 0.1 + 0.2 != 0.3 in floating point.
CREATE TABLE show_price (
    show_id      UUID   NOT NULL REFERENCES show (id),
    section_id   UUID   NOT NULL REFERENCES section (id),
    price_paise  BIGINT NOT NULL CHECK (price_paise > 0),
    PRIMARY KEY (show_id, section_id)
);
