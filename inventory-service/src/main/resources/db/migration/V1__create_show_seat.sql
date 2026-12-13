-- ---------------------------------------------------------------------------
-- inventory_db schema, version 1: one row per seat per show.
--
-- This table is the SOURCE OF TRUTH for seat availability. Redis holds are a
-- fast first filter, but a seat is only really held/booked when this row says so.
--
-- section_name, row_label, seat_number, x, y and price_paise are COPIES of
-- catalog data, taken from the show.created event (a "read model"). Inventory
-- can then draw the whole seat map with one query, without calling catalog.
-- Catalog's seat layout never changes once a show exists, so the copy can't go stale.
-- ---------------------------------------------------------------------------
CREATE TABLE show_seat (
    show_id       UUID         NOT NULL,
    seat_id       UUID         NOT NULL,
    section_id    UUID         NOT NULL,
    section_name  VARCHAR(100) NOT NULL,
    row_label     VARCHAR(5)   NOT NULL,
    seat_number   INT          NOT NULL,
    x             INT          NOT NULL,
    y             INT          NOT NULL,
    price_paise   BIGINT       NOT NULL,

    status        VARCHAR(16)  NOT NULL DEFAULT 'AVAILABLE',
    booking_id    UUID,                    -- who holds/booked it
    held_until    TIMESTAMPTZ,             -- when the hold runs out
    version       BIGINT       NOT NULL DEFAULT 0,   -- optimistic locking (JPA @Version)

    PRIMARY KEY (show_id, seat_id),
    CONSTRAINT chk_show_seat_status CHECK (status IN ('AVAILABLE', 'HELD', 'BOOKED')),
    -- The database refuses nonsense combinations, whatever the Java code does:
    -- a free seat has no owner, a held seat has an owner and an expiry, a booked seat has an owner.
    CONSTRAINT chk_show_seat_owner CHECK (
        (status = 'AVAILABLE' AND booking_id IS NULL     AND held_until IS NULL) OR
        (status = 'HELD'      AND booking_id IS NOT NULL AND held_until IS NOT NULL) OR
        (status = 'BOOKED'    AND booking_id IS NOT NULL)
    )
);

-- The primary key (show_id, seat_id) already serves "all seats of a show".
-- This PARTIAL index only contains HELD rows, so it stays tiny, and makes the
-- Stage 3 expiry sweeper's "HELD and held_until < now()" query cheap.
CREATE INDEX idx_show_seat_hold_expiry ON show_seat (held_until) WHERE status = 'HELD';
