-- ShedLock's lock table (layout required by ShedLock's JDBC provider).
-- One row per scheduled job: whoever manages to set lock_until into the future
-- runs the job; every other instance skips that run.
CREATE TABLE shedlock (
    name        VARCHAR(64)  NOT NULL PRIMARY KEY,
    lock_until  TIMESTAMP    NOT NULL,
    locked_at   TIMESTAMP    NOT NULL,
    locked_by   VARCHAR(255) NOT NULL
);
