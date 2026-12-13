-- ---------------------------------------------------------------------------
-- When each show's ticket sale is open, copied from show.created.
-- Inventory refuses holds outside this window (seats.hold-failed with
-- SALE_NOT_OPEN / SALE_CLOSED), so nobody books before the sale opens, even
-- by calling the API directly.
--
-- Shows created before this migration have no row here and can't be booked:
-- create a fresh show (scripts\dev.ps1 seed).
-- ---------------------------------------------------------------------------
CREATE TABLE show_sale_window (
    show_id         UUID        PRIMARY KEY,
    sale_opens_at   TIMESTAMPTZ NOT NULL,
    sale_closes_at  TIMESTAMPTZ NOT NULL
);
