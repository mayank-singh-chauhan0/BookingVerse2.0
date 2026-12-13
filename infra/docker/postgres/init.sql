-- Runs once, when the Postgres data volume is first created.
-- To run it again: scripts\dev.ps1 reset   (WARNING: deletes all local data)
--
-- Database-per-service: each microservice owns exactly one database and never
-- reads another service's tables. Locally they share one Postgres server to
-- save memory. In production each could live on its own server.

CREATE DATABASE catalog_db;
CREATE DATABASE inventory_db;
CREATE DATABASE booking_db;
CREATE DATABASE payment_db;
CREATE DATABASE notification_db;

-- Keycloak stores realms, users and sessions here
CREATE DATABASE keycloak_db;
