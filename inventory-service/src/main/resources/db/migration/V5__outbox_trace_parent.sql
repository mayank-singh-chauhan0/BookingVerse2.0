-- Stage 7: the W3C traceparent of the request that wrote this row
-- ("00-<32 hex trace id>-<16 hex span id>-<flags>", 55 chars).
-- The outbox relay sends the row LATER, on its own thread, where no trace is
-- active. Storing the context here lets it continue the original trace, so
-- one booking = one trace in Jaeger, across all the Kafka hops.
-- Nullable: rows written outside any trace (scheduled sweepers) have none.
ALTER TABLE outbox_event ADD COLUMN trace_parent VARCHAR(64);