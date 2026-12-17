# FlashSeat 🎟️

> A distributed, event-driven ticket booking platform built for **flash sales**: thousands of users trying to book the same seats in the same second. Built with Spring Boot, Kafka, Redis and PostgreSQL, deployed on Kubernetes.

**Main guarantee:** no seat is ever sold twice and no customer is ever charged twice, even under heavy concurrent load, service crashes or network failures.

![Java](https://img.shields.io/badge/Java-25-orange) ![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.1-brightgreen) ![Kafka](https://img.shields.io/badge/Apache%20Kafka-event--driven-black) ![Redis](https://img.shields.io/badge/Redis-locks%20%26%20queues-red) ![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-blue) ![Kubernetes](https://img.shields.io/badge/Kubernetes-k3s%20%2F%20EKS-326ce5)

---

## Table of Contents

1. [Overview](#1-overview)
2. [The Problem](#2-the-problem)
3. [Features](#3-features)
4. [Architecture](#4-architecture)
5. [Tech Stack](#5-tech-stack)
6. [Services](#6-services)
7. [Core Design: How Correctness Is Guaranteed](#7-core-design-how-correctness-is-guaranteed)
8. [Booking Flow (Saga)](#8-booking-flow-saga)
9. [Kafka Topics & Events](#9-kafka-topics--events)
10. [Database Design](#10-database-design)
11. [API Reference](#11-api-reference)
12. [Project Structure](#12-project-structure)
13. [Getting Started (Local Setup)](#13-getting-started-local-setup)
14. [Configuration](#14-configuration)
15. [Testing Strategy](#15-testing-strategy)
16. [Load Testing & Performance](#16-load-testing--performance)
17. [Observability](#17-observability)
18. [CI/CD Pipeline](#18-cicd-pipeline)
19. [Deployment (Kubernetes)](#19-deployment-kubernetes)
20. [Security](#20-security)
21. [Design Decisions & Trade-offs](#21-design-decisions--trade-offs)
22. [Build Roadmap](#22-build-roadmap)
23. [Future Improvements](#23-future-improvements)

---

## 1. Overview

FlashSeat lets organisers list events (concerts, movies, matches) with a seat map. Users pick seats, hold them for a few minutes, pay, and get a confirmed ticket.

Normal booking apps are easy. FlashSeat is designed for the hard case: a popular show where **50,000 users arrive within seconds** for **2,000 seats**. In that situation, a naive `SELECT ... then UPDATE` approach double-sells seats, the database falls over, and payments get stuck halfway.

FlashSeat solves this with:

- A **virtual waiting room** that admits users at a controlled rate
- **Redis-based atomic seat holds** that expire on their own
- **Optimistic locking in PostgreSQL** as a second safety net
- A **saga** that coordinates booking, payment and confirmation across services, with compensation on failure
- The **transactional outbox pattern**, so database writes and Kafka events never get out of sync
- **Idempotency keys**, so client or network retries never create duplicate bookings or charges

---

## 2. The Problem

| Challenge | What goes wrong in a naive system | FlashSeat's answer |
|---|---|---|
| Two users click the same seat at the same millisecond | Both read "available", both write "booked", seat sold twice | Atomic Redis Lua script + DB optimistic lock (`version` column) |
| User holds seats and leaves | Seats stay locked forever | Holds have a TTL (default 7 min); a sweeper job releases expired holds |
| Payment succeeds but the service crashes before confirming | User charged, no ticket | Saga state persisted in DB; outbox guarantees the event is published; retries resume the saga |
| Client retries "Pay" after a timeout | Charged twice | `Idempotency-Key` header; repeated requests return the stored response |
| 50k users hit the API at once | DB connection pool exhausted, everything times out | Waiting room + gateway rate limiting + Redis in front of the DB |
| Kafka delivers the same event twice | Duplicate side effects | Every consumer is idempotent (inbox table of processed event IDs) |

---

## 3. Features

### User features
- Browse events, shows and venues
- View a live seat map (available / held / booked)
- Join the waiting room for high-demand shows
- Hold up to 6 seats for a limited time
- Pay (mock payment gateway that can simulate failures and delays)
- Receive booking confirmation by email (and an in-app notification)
- View and cancel bookings (with refund)

### Organiser / admin features
- Create venues with seat layouts (sections, rows, seat categories, prices)
- Create events and shows; open or close sales
- Enable the waiting room per show, and set the admission rate
- View live sales dashboard

### Engineering features
- Event-driven microservices over Kafka
- Orchestrated saga with compensating actions
- Transactional outbox + idempotent consumers (inbox)
- Distributed locks and TTL-based holds in Redis
- Gateway rate limiting with Redis token buckets
- OAuth2 / OIDC authentication with Keycloak
- Distributed tracing, metrics and dashboards
- Integration tests with Testcontainers, concurrency tests, k6 load tests
- Docker images, Helm charts, GitHub Actions CI/CD

---

## 4. Architecture

### High-level diagram

```mermaid
flowchart LR
    U[User / Angular SPA] --> GW[API Gateway<br/>Spring Cloud Gateway]
    GW --> KC[Keycloak<br/>OAuth2 / OIDC]
    GW --> WR[Waiting Room Service]
    GW --> EV[Event Catalog Service]
    GW --> INV[Inventory Service]
    GW --> BK[Booking Service<br/>Saga Orchestrator]
    GW --> PAY[Payment Service]

    WR --> R[(Redis)]
    INV --> R
    GW --> R

    EV --> PG1[(Postgres: catalog)]
    INV --> PG2[(Postgres: inventory)]
    BK --> PG3[(Postgres: booking)]
    PAY --> PG4[(Postgres: payment)]

    BK <--> K{{Kafka}}
    INV <--> K
    PAY <--> K
    NT[Notification Service] <--> K
    EV --> K

    PAY --> MB[Mock Bank<br/>random failures/latency]
    NT --> MAIL[Mailpit / SMTP]
```

### Communication style

| Type | Used for | Why |
|---|---|---|
| **Synchronous REST** (client → gateway → service) | Reads (seat map, events), starting a hold, starting a booking | User needs an immediate answer |
| **Asynchronous Kafka events** (service → service) | Everything after booking starts: payment, confirmation, release, notification | Decouples services, survives crashes, absorbs spikes |

Services **do not call each other synchronously** during the booking saga. This avoids cascading failures (one slow service blocking the rest).

### Service discovery

- **Local (Docker Compose):** container DNS names (`http://inventory-service:8083`)
- **Kubernetes:** Kubernetes Service DNS. No Consul/Eureka needed, since the platform already provides discovery and load balancing.

---

## 5. Tech Stack

### Backend
| Technology | Purpose |
|---|---|
| **Java 25 LTS** | Language (records, virtual threads, pattern matching) |
| **Spring Boot 4.1** | Service framework |
| **Spring Cloud 2025.1** | Release train for Gateway and Circuit Breaker |
| **Spring Cloud Gateway** | API gateway, routing, rate limiting, auth relay |
| **Spring Security + OAuth2 Resource Server** | JWT validation in every service |
| **Keycloak** | Identity provider (users, roles: `USER`, `ORGANIZER`, `ADMIN`) |
| **Spring Data JPA + Hibernate** | Persistence |
| **PostgreSQL 16** | Primary database (one per service) |
| **Flyway** | Database migrations |
| **Spring Kafka** | Event publishing and consuming |
| **Apache Kafka (KRaft mode)** | Event backbone |
| **Redis 7 + Spring Data Redis (Lettuce)** | Seat holds (Lua scripts), waiting room queue, rate limiting, caching, idempotency store |
| **Resilience4j** | Circuit breaker, retry and timeouts around the mock bank |
| **ShedLock** | Makes scheduled jobs (hold sweeper, outbox relay) run on only one instance |
| **MapStruct** | DTO ↔ entity mapping |
| **Lombok** | Less boilerplate |
| **springdoc-openapi** | Swagger UI per service |

### Frontend
| Technology | Purpose |
|---|---|
| **Angular 22** (standalone components, signals, zoneless) | SPA: events, live seat map, waiting room, checkout, my bookings |
| **Plain CSS** | UI (a minimal app: no component library to learn or explain) |
| **keycloak-js** | Login: Authorization Code + PKCE, tokens in memory, silent check-sso |
| **Server-Sent Events (SSE)** | Live seat map (`EventSource`) and waiting-room position (`fetch` stream, needs the auth header) |
| **Vitest** | Unit tests (the Angular CLI default) |
| **nginx** | Serves the built app in Docker (`frontend` container, port 4200) |

### Infrastructure & DevOps
| Technology | Purpose |
|---|---|
| **Docker + Docker Compose** | Local environment |
| **Kubernetes (k3s locally / AWS EKS or a VM in the cloud)** | Deployment |
| **Helm** | Kubernetes packaging |
| **GitHub Actions** | CI/CD |
| **SonarQube / SonarCloud** | Code quality gate |
| **Trivy** | Container image vulnerability scanning |
| **GitHub Container Registry (GHCR)** | Image registry |

### Observability
| Technology | Purpose |
|---|---|
| **Micrometer + Prometheus** | Metrics |
| **Grafana** | Dashboards |
| **OpenTelemetry (Micrometer Tracing) + Jaeger** | Distributed tracing across HTTP, Kafka and the outbox |
| **Loki + Grafana Alloy** | Centralised JSON logs, linked to traces |
| **Logback JSON encoder** | Structured logs with `traceId` |

### Testing
| Technology | Purpose |
|---|---|
| **JUnit 5 + Mockito + AssertJ** | Unit tests |
| **Testcontainers** (Postgres, Kafka, Redis) | Integration tests with real dependencies |
| **Awaitility** | Asserting asynchronous (Kafka) outcomes |
| **WireMock** | Faking the mock bank in tests |
| **Spring Cloud Contract** (optional) | Contract tests between services |
| **k6** | Load and spike testing |

---

## 6. Services

| Service | Port | Responsibility | Owns data |
|---|---|---|---|
| `api-gateway` | 8080 | Single entry point; routing, JWT validation, rate limiting, waiting-room token check, CORS | — |
| `event-catalog-service` | 8081 | Venues, seat layouts, events, shows, pricing | `catalog_db` |
| `waiting-room-service` | 8082 | Queues users for high-demand shows; admits them at a fixed rate; issues admission tokens | Redis only |
| `inventory-service` | 8083 | Seat availability per show; holds, releases, final booking of seats | `inventory_db` + Redis |
| `booking-service` | 8084 | Booking lifecycle; **saga orchestrator**; idempotency | `booking_db` |
| `payment-service` | 8085 | Payment intents, calls the mock bank, refunds, ledger entries | `payment_db` |
| `notification-service` | 8086 | Email / in-app notifications from Kafka events | `notification_db` |
| `mock-bank` | 8090 | Fake payment provider with configurable failure rate and latency | — |
| `common-lib` | — | Shared event schemas, outbox/inbox code, error model, tracing config | — |

---

## 7. Core Design: How Correctness Is Guaranteed

### 7.1 Seat holding: two layers of protection

**Layer 1: Redis (fast path, handles the concurrency spike)**

A seat hold is a Redis key:

```
seat:hold:{showId}:{seatId}  ->  {bookingId}   (TTL = 420 seconds)
```

Holding several seats must be **all-or-nothing**, so it runs as a single Lua script (Redis runs Lua scripts atomically):

(In the real key the showId is wrapped in a Redis Cluster hash tag, `seat:hold:{<showId>}:<seatId>`, so all seats of a show live on one cluster node, which a multi-key Lua script requires.)

```lua
-- KEYS = seat keys, ARGV[1] = bookingId, ARGV[2] = ttlSeconds
for i, key in ipairs(KEYS) do
  if redis.call('EXISTS', key) == 1 then
    return 0            -- at least one seat already held, nobody gets anything
  end
end
for i, key in ipairs(KEYS) do
  redis.call('SET', key, ARGV[1], 'EX', ARGV[2])
end
return 1
```

Release uses a script that deletes a key **only if it still belongs to the same bookingId**, so a slow request can't release someone else's hold.

**Layer 2: PostgreSQL (source of truth)**

Each `show_seat` row has a `status` and a `version` column. Final booking runs:

```sql
UPDATE show_seat
SET status = 'BOOKED', booking_id = :bookingId, version = version + 1
WHERE show_id = :showId AND seat_id IN (:seatIds)
  AND status = 'HELD' AND booking_id = :bookingId;
```

If the number of updated rows ≠ number of seats requested, the transaction rolls back. Even if Redis lost data (restart, failover), the database never allows a double booking.

### 7.2 Hold expiry

- Redis TTL removes the hold key on its own.
- `HoldExpirySweeper` (scheduled every 30s, guarded by ShedLock) finds `HELD` rows where `held_until < now()`, sets them back to `AVAILABLE`, and publishes `seats.released`.
- The booking saga has its own timeout: if payment isn't completed before the hold expires, the booking moves to `EXPIRED`.

### 7.3 Transactional outbox

Problem: "save to DB, then send to Kafka" breaks if the service crashes between the two steps.

Solution: write the event into an `outbox_event` table **in the same database transaction** as the business change. A relay then publishes it:

```
@Transactional
  bookingRepository.save(booking)
  outboxRepository.save(new OutboxEvent("booking.created", payload))
-- commit: both or neither

OutboxRelay (every 50 ms, ShedLock; repeats while batches are full):
  SELECT * FROM outbox_event WHERE published_at IS NULL
  ORDER BY created_at LIMIT 100 FOR UPDATE SKIP LOCKED;
  -> kafkaTemplate.send(...).get()
  -> UPDATE outbox_event SET published_at = now()
```

This gives **at-least-once** delivery. (Upgrade path: replace the polling relay with Debezium CDC.)

### 7.4 Idempotent consumers (inbox)

Because delivery is at-least-once, every consumer records processed event IDs:

```sql
INSERT INTO processed_event (event_id, consumer) VALUES (:id, :consumer)
ON CONFLICT DO NOTHING;
-- 0 rows inserted -> duplicate, skip
```

The insert and the business logic run in the same transaction.

### 7.5 Idempotent APIs

`POST /api/bookings` and `POST /api/bookings/{id}/pay` require an `Idempotency-Key` header (a UUID the client generates once per user action). Keys are scoped per user and kept for 24 hours.

Everything happens in **one Postgres transaction** (no Redis, no `IN_PROGRESS` state):

1. `INSERT INTO idempotency_key ... ON CONFLICT DO NOTHING`.
2. One row inserted: this is the first request. Run the action (in the same transaction) and store its response in the row.
3. No row inserted: the key is known. If the request fingerprint (SHA-256 of endpoint + body) differs, answer `422 idempotency-key-reused`. Otherwise return the stored response with `Idempotent-Replayed: true`.

When two retries arrive at the same moment, the second `INSERT` waits on the first transaction's uncommitted row. It then replays the first answer, or takes over if the first rolled back. Errors (4xx) roll back, so they don't use up the key.

### 7.6 Waiting room

For shows marked `highDemand = true`:

1. When catalog publishes `show.created` with `highDemand = true`, waiting-room-service opens a queue: hash `wr:{showId}:config` (rate, sale window). That key existing is what makes a show "high-demand" for the gateway.
2. User calls `POST /api/waiting-room/{showId}/join` and is added to the sorted set `wr:{showId}:queue`. After the sale opens, the score is the join time (first come, first served). Before it opens, each early joiner gets a **random place ahead of everyone who comes later** (a lottery, so refreshing fastest at opening time doesn't win).
3. Every second, every waiting-room instance runs `admit.lua`. It uses **Redis's own clock** to admit `elapsed × rate` users (ZPOPMIN → `wr:{showId}:admitted`, score = admitted-at). The script is atomic and remembers `last-admit`, so the rate is exact with any number of instances and **no lock**.
4. An admitted user gets an **admission token**: a JWT signed with HS256 (shared secret), with `sub` = user, `showId`, and `exp` = admitted-at + 10 min. Asking again never extends it.
5. The gateway's `WaitingRoom` filter on `POST /api/bookings` reads `showId` from the body. If `wr:{showId}:config` exists, it requires `X-Admission-Token`: valid signature and expiry, same user, same show. Otherwise it returns 403 (`admission-required` / `admission-invalid`). If Redis is down it **fails closed** (503).
6. The client follows its position over SSE (`GET .../stream`, one `status` event per second until admitted) or polls `GET .../status`.

The keys use a `{showId}` hash tag, so one show's keys stay together on one Redis Cluster slot and the Lua script may touch all of them. This turns a 50k-request spike into a steady stream the backend can handle.

### 7.7 Rate limiting

Spring Cloud Gateway's `RequestRateLimiter` with the Redis token bucket, as a default filter on every route:
- per user (`user:<sub>`): 20 req/s burst, 10 req/s steady (`FLASHSEAT_RATE_LIMIT_BURST`, `FLASHSEAT_RATE_LIMIT_PER_SECOND`)
- per IP (`ip:<address>`) for anonymous calls
- over the limit = `429 Too Many Requests`; every answer carries `X-RateLimit-Remaining`
- if Redis is down the limiter **fails open** (requests pass): losing throttling briefly is better than losing the site

### 7.8 Resilience

- `payment-service → mock-bank` is wrapped with Resilience4j: **timeout 2s, retry 3× with exponential backoff, circuit breaker** (opens at 50% failures over 20 calls, minimum 10).
- A timeout or 5xx from the bank means "outcome unknown", never "failed". The payment stays PENDING, and a **reconciler** asks the bank (`GET /charges/by-key/{paymentId}`) before charging again with the same idempotency key.
- Kafka consumers use **retry topics + a dead-letter topic**: a failed message goes to `<topic>-<service>-retry` (4 attempts, 2 s apart) and then to `<topic>-<service>-dlt`. The service name is in the topic because one topic can have several consumer groups (`show.created` is read by inventory AND waiting-room), and a failure in one service must not be replayed to the other, so one bad message doesn't block a partition. Messages that can't be parsed go straight to the DLT.
- Every service exposes liveness/readiness probes via Spring Boot Actuator.

---

## 8. Booking Flow (Saga)

### Booking states

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> SEATS_HELD: seats.held
    PENDING --> FAILED: seats.hold-failed
    PENDING --> CANCELLED: user cancels
    PENDING --> EXPIRED: no answer from inventory
    SEATS_HELD --> PAYMENT_PENDING: payment.requested
    SEATS_HELD --> CANCELLED: user cancels -> release seats
    PAYMENT_PENDING --> CONFIRMING: payment.succeeded -> booking.confirm
    CONFIRMING --> CONFIRMED: seats.booked
    CONFIRMING --> FAILED: seats.book-failed -> refund
    PAYMENT_PENDING --> CANCELLED: payment.failed -> release seats
    SEATS_HELD --> EXPIRED: hold timeout -> release seats
    PAYMENT_PENDING --> EXPIRED: hold timeout -> refund if charged, release seats
    CONFIRMED --> REFUND_PENDING: user cancels -> release booked seats + payment.refund-requested
    REFUND_PENDING --> REFUNDED: payment.refunded
```

### Happy path

```mermaid
sequenceDiagram
    participant C as Client
    participant B as Booking Svc
    participant I as Inventory Svc
    participant P as Payment Svc
    participant N as Notification Svc

    C->>B: POST /bookings (Idempotency-Key, showId, seatIds)
    B->>B: save PENDING + outbox(booking.created)
    B-->>C: 202 Accepted {bookingId, status: PENDING}
    B->>I: booking.created (Kafka)
    I->>I: Lua hold in Redis + mark HELD in DB
    I->>B: seats.held
    B->>B: SEATS_HELD
    C->>B: POST /bookings/{id}/pay (Idempotency-Key)
    B->>P: payment.requested
    P->>P: call mock bank (Resilience4j)
    P->>B: payment.succeeded
    B->>I: booking.confirm
    I->>I: HELD -> BOOKED (optimistic check)
    I->>B: seats.booked
    B->>B: CONFIRMED
    B->>N: booking.confirmed
    N-->>C: email + in-app notification
```

### Compensation (payment fails)

`payment.failed` → booking-service marks `CANCELLED` → publishes `seats.release` → inventory removes the Redis keys and resets rows to `AVAILABLE` → publishes `seats.released` → the seat map updates over SSE.

### Edge case: payment succeeds after the hold has expired

The booking is already `EXPIRED`, so booking-service publishes `payment.refund-requested`. The user is refunded automatically, and the seats are not reassigned to them. This case has a dedicated integration test.

---

## 9. Kafka Topics & Events

| Topic | Producer | Consumers | Key |
|---|---|---|---|
| `booking.created` | booking | inventory | bookingId |
| `seats.held` | inventory | booking | bookingId |
| `seats.hold-failed` | inventory | booking | bookingId |
| `payment.requested` | booking | payment | bookingId |
| `payment.succeeded` | payment | booking | bookingId |
| `payment.failed` | payment | booking | bookingId |
| `payment.refund-requested` | booking | payment | bookingId |
| `payment.refunded` | payment | booking, notification | bookingId |
| `booking.confirm` | booking | inventory | bookingId |
| `seats.booked` | inventory | booking | bookingId |
| `seats.book-failed` | inventory | booking | bookingId |
| `seats.release` | booking | inventory | bookingId |
| `seats.released` | inventory | booking | showId |
| `booking.confirmed` | booking | notification | bookingId |
| `booking.cancelled` | booking | notification | bookingId |
| `show.created` / `show.updated` | catalog | inventory, waiting-room | showId |
| `<topic>-<service>-retry` / `<topic>-<service>-dlt` | Spring Kafka (retry topics) | the same service / ops, alerting | original key |

**Partitioning:** booking topics are keyed by `bookingId`, so all events of one booking are processed in order. Default 6 partitions per topic.

### Event envelope (shared in `common-lib`)

```json
{
  "eventId": "8f2c1a8e-...-uuid",
  "eventType": "seats.held",
  "aggregateId": "b-102938",
  "occurredAt": "2026-12-09T14:22:01.123Z",
  "traceId": "4bf92f3577b34da6a3ce929d0e0e4736",
  "version": 1,
  "payload": {
    "bookingId": "b-102938",
    "showId": "s-55",
    "seatIds": ["A-12", "A-13"],
    "heldUntil": "2026-12-09T14:29:01Z"
  }
}
```

Payloads are Java `record`s serialised as JSON. (Upgrade path: Avro + Schema Registry.)

---

## 10. Database Design

Each service owns its own database (**database-per-service**). No service reads another service's tables.

### `catalog_db` (event-catalog-service)

```sql
venue        (id, name, city, address, created_at)
section      (id, venue_id FK, name)                       -- e.g. "Gold", "Silver"
seat         (id, section_id FK, row_label, seat_number, x, y)  -- x,y for seat map drawing
event        (id, title, description, category, organizer_id, poster_url, created_at)
show         (id, event_id FK, venue_id FK, starts_at, sale_opens_at, sale_closes_at,
              status, high_demand BOOLEAN, admit_rate_per_sec INT)
show_price   (show_id FK, section_id FK, price_paise BIGINT, PRIMARY KEY(show_id, section_id))
```

### `inventory_db` (inventory-service)

```sql
show_seat (
  show_id      UUID,
  seat_id      UUID,
  section_id   UUID,
  -- read-model copy from show.created, so the seat map needs no call to catalog:
  section_name VARCHAR(100), row_label VARCHAR(5), seat_number INT, x INT, y INT, price_paise BIGINT,
  status       VARCHAR(16) NOT NULL,   -- AVAILABLE | HELD | BOOKED
  booking_id   UUID NULL,
  held_until   TIMESTAMPTZ NULL,
  version      BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (show_id, seat_id)
  -- + CHECK constraints: AVAILABLE has no owner; HELD has owner + held_until; BOOKED has owner
);
CREATE INDEX idx_show_seat_hold_expiry ON show_seat (held_until) WHERE status = 'HELD';

outbox_event    (id, aggregate_id, event_type, payload JSONB, created_at, published_at)
processed_event (event_id, consumer, processed_at, PRIMARY KEY(event_id, consumer))
shedlock        (name, lock_until, locked_at, locked_by)
```

### `booking_db` (booking-service)

```sql
booking (
  id              UUID PRIMARY KEY,
  user_id         VARCHAR NOT NULL,
  show_id         UUID NOT NULL,
  status          VARCHAR(20) NOT NULL,
  total_paise     BIGINT,              -- NULL until inventory replies with the prices
  hold_expires_at TIMESTAMPTZ,
  payment_id      VARCHAR(64),         -- needed for refunds
  failure_reason  VARCHAR(255),
  created_at      TIMESTAMPTZ NOT NULL,
  updated_at      TIMESTAMPTZ NOT NULL,
  version         BIGINT NOT NULL DEFAULT 0
);
booking_item     (booking_id FK, seat_id, price_paise)
booking_history  (id, booking_id FK, from_status, to_status, reason, at)  -- audit trail
idempotency_key  (user_id, idem_key, request_hash, response JSONB, created_at)  -- PK (user_id, idem_key)
outbox_event / processed_event / shedlock   -- same as above
```

Statuses: `PENDING, SEATS_HELD, PAYMENT_PENDING, CONFIRMING, CONFIRMED, REFUND_PENDING, REFUNDED, FAILED, CANCELLED, EXPIRED`.

### `payment_db` (payment-service)

```sql
payment (id,                         -- also the bank's idempotency key
         booking_id UNIQUE, user_id, amount_paise, card_token,
         status PENDING|SUCCEEDED|FAILED|REFUNDED, bank_charge_id, failure_reason,
         attempts, last_error, next_attempt_at,   -- reconciler bookkeeping
         created_at, updated_at, version)
refund  (id, payment_id UNIQUE FK, amount_paise, reason, status PENDING|SUCCEEDED|FAILED,
         bank_refund_id, attempts, last_error, next_attempt_at, created_at, updated_at, version)
ledger_entry (id, payment_id FK, account BANK|TICKET_SALES, direction DEBIT|CREDIT,
              amount_paise, description, created_at)  -- append-only double entry
outbox_event / processed_event / shedlock
```

> Money is stored as **integers in paise**, never as floating point.

### `notification_db` (notification-service)

```sql
notification (id, user_id, channel, template, payload JSONB, status, sent_at)
processed_event
```

### Redis keys

| Key | Type | TTL | Purpose |
|---|---|---|---|
| `seat:hold:{showId}:{seatId}` | String | 420s | Seat hold → bookingId |
| `wr:{showId}:config` | Hash | sale end + 1 h | Rate and sale window; exists = high-demand show |
| `wr:{showId}:queue` | Sorted set | sale end + 1 h | Waiting queue (score = place in line) |
| `wr:{showId}:admitted` | Sorted set | 10 min/entry | Admitted users (score = admitted at, ms) |
| `wr:{showId}:last-admit` | String | sale end + 1 h | When `admit.lua` last admitted anyone |
| `wr:shows` | Set | — | Shows the admission ticker works on |
| `request_rate_limiter.{user:<sub>\|ip:<addr>}.tokens` / `.timestamp` | String | seconds | Gateway token buckets |

Live seat changes are not stored: inventory publishes them on the Redis pub/sub channel `inventory:seat-changes` after each commit, and every inventory instance forwards them to its own SSE clients and drops its cached seat map (kept in memory for at most 1 s, see `SeatMapCache`).

---

## 11. API Reference

All endpoints go through the gateway at `http://localhost:8080`. Swagger UI for each service: `http://localhost:808X/swagger-ui.html`.

### Catalog
| Method | Endpoint | Role | Description |
|---|---|---|---|
| GET | `/api/events?city=&category=&page=` | public | List events |
| GET | `/api/events/{eventId}` | public | Event details + shows |
| POST | `/api/events` | ORGANIZER | Create event |
| POST | `/api/venues` | ADMIN | Create venue with seat layout |
| GET | `/api/venues`, `/api/venues/{venueId}` | public | List venues / venue with sections (organizers need the ids) |
| POST | `/api/events/{eventId}/shows` | ORGANIZER | Create show (prices, high-demand flag) |

### Waiting room
| Method | Endpoint | Description |
|---|---|---|
| POST | `/api/waiting-room/{showId}/join` | Join queue (idempotent); returns the status |
| GET | `/api/waiting-room/{showId}/status` | Position, estimated wait; `admissionToken` once admitted |
| GET | `/api/waiting-room/{showId}/stream` (SSE) | The same status every second until admitted |
| DELETE | `/api/waiting-room/{showId}` | Leave the queue |
| PUT | `/api/waiting-room/{showId}/rate` | ADMIN: change users admitted per second (`{"perSecond": 100}`) |

`POST /api/bookings` for a high-demand show needs the header `X-Admission-Token`.

### Inventory
| Method | Endpoint | Description |
|---|---|---|
| GET | `/api/shows/{showId}/seats` | Seat map with statuses |
| GET | `/api/shows/{showId}/seats/stream` (SSE) | Live seat changes: `ready`, then `seats` events `{seatIds, status}` (status `null` = reload the map) |

### Booking
| Method | Endpoint | Headers | Description |
|---|---|---|---|
| POST | `/api/bookings` | `Idempotency-Key`, `X-Admission-Token` (if high-demand) | Start booking `{showId, seatIds[]}` → `202 {bookingId, status}` |
| GET | `/api/bookings/{id}` | — | Booking status (client polls or uses SSE) |
| POST | `/api/bookings/{id}/pay` | `Idempotency-Key` | Start payment `{cardToken}` → `202` |
| POST | `/api/bookings/{id}/cancel` | — | Cancel; a CONFIRMED booking is refunded (`REFUND_PENDING` → `REFUNDED`) |
| GET | `/api/bookings/me` | — | My bookings |

### Payments
| Method | Endpoint | Description |
|---|---|---|
| GET | `/api/payments/by-booking/{bookingId}` | Payment, refund and ledger lines (owner or ADMIN) |

### Error format (RFC 7807 Problem Details)

```json
{
  "type": "https://flashseat.dev/errors/seats-unavailable",
  "title": "Seats unavailable",
  "status": 409,
  "detail": "Seats A-12, A-13 are no longer available",
  "instance": "/api/bookings",
  "traceId": "4bf92f3577b34da6a3ce929d0e0e4736"
}
```

---

## 12. Project Structure

Maven multi-module monorepo:

```
flashseat/
├── README.md
├── pom.xml                          # parent POM: Java 25, Spring Boot BOM, Spring Cloud BOM, Testcontainers BOM
├── scripts/
│   ├── dev.ps1                      # Windows helper: infra-up, app-up, test, token, whoami, down, reset
│   └── load-test.ps1                # k6 load tests + the audit that checks the databases afterwards
├── .github/
│   └── workflows/
│       ├── ci.yml                   # build, test, Sonar, Trivy on every PR
│       └── cd.yml                   # build & push images, helm upgrade on main
├── docs/
│   ├── guide/                       # every file explained, with interview questions: start at guide/README.md
│   ├── stages/                      # how it was built, stage by stage
│   ├── architecture.md
│   ├── adr/                         # Architecture Decision Records
│   │   ├── 001-saga-orchestration-vs-choreography.md
│   │   ├── 002-redis-plus-db-for-seat-locking.md
│   │   ├── 003-polling-outbox-vs-debezium.md
│   │   └── 004-no-service-registry-on-k8s.md
│   ├── diagrams/
│   └── load-test-results/           # results table + raw JSON of each run
│
├── common-lib/                      # shared code (published as a Maven module)
│   └── src/main/java/dev/flashseat/common/
│       ├── event/                   # EventEnvelope, all event payload records
│       ├── outbox/                  # OutboxEvent entity, OutboxPublisher, OutboxRelay
│       ├── inbox/                   # ProcessedEvent entity, @IdempotentConsumer support
│       ├── idempotency/             # IdempotencyFilter, IdempotencyStore
│       ├── error/                   # ProblemDetail exceptions + global handler
│       ├── security/                # JWT role converter for Keycloak
│       └── tracing/                 # Kafka header trace propagation config
│
├── api-gateway/
│   └── src/main/
│       ├── java/dev/flashseat/gateway/
│       │   ├── GatewayApplication.java
│       │   ├── config/              # routes, CORS, security, rate limiter key resolver
│       │   └── filter/              # WaitingRoomGatewayFilterFactory, CorrelationIdFilter
│       └── resources/application.yml
│
├── event-catalog-service/
├── waiting-room-service/
├── inventory-service/               # (detailed layout below; other services follow the same pattern)
├── booking-service/
├── payment-service/
├── notification-service/
├── mock-bank/
│
├── frontend/                        # Angular app (Dockerfile: Node build → nginx)
│   ├── public/config.json           # runtime config: gateway + Keycloak URLs
│   └── src/app/
│       ├── core/                    # auth (keycloak-js, interceptor, guard), API client, SSE, idempotency keys, errors
│       ├── features/
│       │   ├── events/              # list + detail pages
│       │   ├── seat-map/            # SVG seat map + SSE updates (LiveSeats)
│       │   ├── waiting-room/        # queue position screen
│       │   ├── checkout/            # hold timer, payment
│       │   └── my-bookings/
│       └── shared/                  # paise pipe
│
├── infra/
│   ├── docker/
│   │   ├── docker-compose.yml       # full stack
│   │   ├── docker-compose.untuned.yml # the settings from before the load tests, to compare
│   │   ├── docker-compose.infra.yml # only Postgres, Kafka, Redis, Keycloak, observability
│   │   ├── postgres/init.sql        # creates the 5 databases
│   │   ├── keycloak/flashseat-realm.json  # realm, clients, roles, test users
│   │   └── observability/           # Stage 7, compose profiles "obs" and "app"
│   │       ├── prometheus/          # prometheus.yml (scrape targets), alerts.yml (6 rules)
│   │       ├── alertmanager/        # alertmanager.yml: alert emails to Mailpit
│   │       ├── loki/loki.yml        # log storage
│   │       ├── alloy/config.alloy   # ships container logs to Loki
│   │       └── grafana/
│   │           ├── provisioning/    # datasources (Prometheus, Loki, Jaeger, linked) + dashboard provider
│   │           └── dashboards/      # flashseat-business.json, flashseat-services.json
│   ├── helm/
│   │   └── flashseat/
│   │       ├── Chart.yaml
│   │       ├── values.yaml
│   │       ├── values-prod.yaml
│   │       └── templates/           # deployment, service, hpa, configmap, ingress per service
│   └── k8s/                         # one-off manifests (namespaces, secrets templates)
│
└── load-tests/
    └── k6/
        ├── lib/flashseat.js         # login, create a show with N seats, metrics
        ├── prepare-users.js         # creates and logs in thousands of Keycloak users
        ├── flash-sale-spike.js      # thousands of virtual users fighting for 500 seats
        ├── steady-browse.js         # read-heavy traffic
        └── idempotency-retry.js     # same key retried many times
```

### Inside one service (`inventory-service`)

Organised **by feature**, with a thin layered structure inside each feature:

```
inventory-service/
├── Dockerfile                       # multi-stage, layered jar, non-root user
├── pom.xml
└── src/
    ├── main/
    │   ├── java/dev/flashseat/inventory/
    │   │   ├── InventoryApplication.java
    │   │   ├── config/
    │   │   │   ├── KafkaConfig.java          # topics, retry topics, DLT
    │   │   │   ├── RedisConfig.java          # Redisson client, Lua script beans
    │   │   │   ├── SecurityConfig.java
    │   │   │   └── SchedulingConfig.java     # ShedLock
    │   │   ├── seat/
    │   │   │   ├── api/
    │   │   │   │   ├── SeatMapController.java
    │   │   │   │   ├── SeatStreamController.java   # SSE
    │   │   │   │   └── dto/SeatMapResponse.java
    │   │   │   ├── domain/
    │   │   │   │   ├── ShowSeat.java              # entity with @Version
    │   │   │   │   ├── ShowSeatId.java
    │   │   │   │   └── SeatStatus.java
    │   │   │   ├── repository/
    │   │   │   │   ├── ShowSeatRepository.java
    │   │   │   │   └── SaleWindowRepository.java  # sale open/close per show
    │   │   │   └── service/
    │   │   │       ├── SeatHoldService.java       # Redis Lua + DB update (hold + release)
    │   │   │       ├── SeatBookingService.java    # HELD -> BOOKED
    │   │   │       ├── ShowSeatInitializer.java   # show.created -> show_seat rows
    │   │   │       └── HoldExpirySweeper.java     # @Scheduled + @SchedulerLock
    │   │   ├── messaging/
    │   │   │   ├── BookingEventsListener.java     # booking.created, booking.confirm, seats.release (+ inbox)
    │   │   │   ├── BookingCommandHandler.java     # inventory's saga steps, replies via the outbox
    │   │   │   └── ShowEventsListener.java        # show.created -> create show_seat rows
    │   │   └── redis/
    │   │       └── SeatLockScripts.java
    │   └── resources/
    │       ├── application.yml
    │       ├── application-local.yml
    │       ├── application-k8s.yml
    │       ├── scripts/
    │       │   ├── hold_seats.lua
    │       │   ├── release_seats.lua
    │       │   └── mark_booked.lua               # sold seats' keys stop expiring
    │       └── db/migration/
    │           ├── V1__create_show_seat.sql
    │           ├── V2__create_outbox_inbox.sql
    │           ├── V3__create_shedlock.sql
    │           └── V4__create_show_sale_window.sql
    └── test/java/dev/flashseat/inventory/
        ├── seat/service/SeatHoldServiceTest.java              # unit
        ├── seat/SeatHoldConcurrencyIT.java                     # 500 threads, 1 seat -> exactly 1 winner
        ├── messaging/BookingCommandsIT.java                    # saga commands on Testcontainers Kafka + Postgres + Redis
        └── support/TestcontainersConfiguration.java            # shared containers
```

---

## 13. Getting Started (Local Setup)

### Prerequisites
- Java 25 LTS, Maven 3.9+
- Docker Desktop (8 GB RAM allocated recommended)
- Node 24 (optional: `dev.ps1 ui-test` / `ui-dev` run Node in Docker)
- k6 is not needed: the load tests run it in Docker

### Run everything

```bash
git clone https://github.com/<you>/flashseat.git
cd flashseat

# 1. Build all services
./mvnw clean package -DskipTests

# 2. Start infrastructure + services
.\scripts\dev.ps1 app-up    # build jars + docker compose --profile app up -d --build

# 3. Seed a demo show with 500 seats
.\scripts\dev.ps1 seed

# 4. Open the frontend (started by app-up, served by nginx)
start http://localhost:4200
```

### Run only infrastructure (develop services from your IDE)

```bash
docker compose -f infra/docker/docker-compose.infra.yml up -d
./mvnw -pl inventory-service spring-boot:run -Dspring-boot.run.profiles=local
```

### Local URLs

| Tool | URL | Login |
|---|---|---|
| Frontend | http://localhost:4200 | `user1` / `password` |
| API Gateway | http://localhost:8080 | — |
| Keycloak | http://localhost:8180 | `admin` / `admin` |
| Kafka UI | http://localhost:8089 | — |
| Grafana | http://localhost:3000 | anonymous view; `admin` / `admin` to edit |
| Prometheus | http://localhost:9090 | — |
| Jaeger | http://localhost:16686 | — |
| Alertmanager | http://localhost:9093 | — |
| Mailpit (emails) | http://localhost:8025 | — |
| RedisInsight | http://localhost:5540 | — |

### Helper script commands (Windows PowerShell)

```powershell
.\scripts\dev.ps1 infra-up        # start infrastructure only
.\scripts\dev.ps1 app-up          # build + start infrastructure, services and observability
.\scripts\dev.ps1 obs-up          # infrastructure + observability (services from the IDE)
.\scripts\dev.ps1 obs             # print Grafana / Jaeger / Prometheus URLs
.\scripts\dev.ps1 status          # containers and health
.\scripts\dev.ps1 logs keycloak   # follow one container's logs
.\scripts\dev.ps1 test            # unit + integration tests
.\scripts\dev.ps1 token user1     # access token to clipboard
.\scripts\dev.ps1 whoami admin1   # call /api/gateway/me as that user
.\scripts\dev.ps1 seed            # demo venue, event and high-demand show
.\scripts\dev.ps1 queue <showId>  # join the waiting room and wait for admission
.\scripts\dev.ps1 book <showId>   # queue, book 2 seats and pay as user1
.\scripts\dev.ps1 watch-seats <showId>   # live seat-map events (SSE)
.\scripts\dev.ps1 flood           # 60 quick requests: see the 429s
.\scripts\dev.ps1 ui-test         # frontend unit tests + build (Node in Docker)
.\scripts\dev.ps1 ui-dev          # frontend dev server with live reload on :4200
.\scripts\dev.ps1 down            # stop (keep data)
.\scripts\dev.ps1 reset           # stop and delete all local data

.\scripts\load-test.ps1 up                  # start the stack for load tests
.\scripts\load-test.ps1 users -Users 2000   # create and log in the test users
.\scripts\load-test.ps1 spike -Users 2000   # the flash sale, then the audit
```

---

## 14. Configuration

Secrets are never committed. Locally they come from `.env` (gitignored, copy from `.env.example`); in Kubernetes they come from Secrets.

| Variable | Default | Description |
|---|---|---|
| `SPRING_PROFILES_ACTIVE` | `local` | `local` / `k8s` |
| `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` | — | Per-service Postgres |
| `KAFKA_BOOTSTRAP_SERVERS` | `localhost:9092` | Kafka brokers |
| `REDIS_HOST`, `REDIS_PORT` | `localhost`, `6379` | Redis |
| `KEYCLOAK_ISSUER_URI` | `http://localhost:8180/realms/flashseat` | JWT issuer |
| `FLASHSEAT_HOLD_TTL_SECONDS` | `420` | Seat hold duration |
| `FLASHSEAT_MAX_SEATS_PER_BOOKING` | `6` | Limit per booking |
| `FLASHSEAT_WAITING_ROOM_DEFAULT_RATE` | `50` | Users admitted per second |
| `ADMISSION_TOKEN_SECRET` | dev-only value | HS256 secret shared by waiting-room (signs) and gateway (verifies), ≥ 32 bytes |
| `FLASHSEAT_RATE_LIMIT_PER_SECOND`, `FLASHSEAT_RATE_LIMIT_BURST` | `10`, `20` | Gateway token bucket per user / IP |
| `FLASHSEAT_OUTBOX_POLL_INTERVAL_MS` | `50` | Outbox relay interval |
| `DB_POOL_SIZE` | `20` | Database connections per instance (booking, inventory, payment) |
| `KAFKA_LISTENER_CONCURRENCY` | `6` | Threads per Kafka listener; at most the number of partitions (6), shared by all instances |
| `FLASHSEAT_HTTP_MAX_CONCURRENT_REQUESTS` | `200` | Requests one instance works on at once; the rest wait |
| `TRACING_SAMPLING_PROBABILITY` | `1.0` | Share of requests that are traced |
| `MOCK_BANK_FAILURE_RATE` | `0.1` | 10% of payments fail |
| `MOCK_BANK_LATENCY_MS` | `100-1500` | Random latency range |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | `http://localhost:4317` | Tracing collector |

---

## 15. Testing Strategy

| Level | Tooling | Examples |
|---|---|---|
| **Unit** | JUnit 5, Mockito | Saga state transitions; price calculation; idempotency hash comparison |
| **Integration** | Testcontainers (Postgres, Kafka, Redis), Awaitility | Full saga within one service with real Kafka; outbox relay publishes exactly once |
| **Concurrency** | `ExecutorService` + `CountDownLatch` | 500 threads try to hold the same seat → **exactly 1** succeeds; overlapping multi-seat requests never partially succeed |
| **Failure** | WireMock, Testcontainers pause | Mock bank times out → circuit breaker opens; Kafka paused → outbox backlog drains after resume; duplicate events → processed once |
| **End-to-end** | Docker Compose + REST Assured | Join queue → hold → pay → CONFIRMED; payment fail → seats released |
| **Load** | k6 | See next section |

Coverage target: **80%+ on service and domain packages**, enforced by JaCoCo in CI.

### The most important test

```java
@Test
void onlyOneUserCanHoldASeat_under500ConcurrentRequests() throws Exception {
    int threads = 500;
    var start = new CountDownLatch(1);
    var successes = new AtomicInteger();
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                start.await();
                if (seatHoldService.hold(showId, List.of(seatA1), UUID.randomUUID())) {
                    successes.incrementAndGet();
                }
                return null;
            });
        }
        start.countDown();
    }
    assertThat(successes.get()).isEqualTo(1);
    assertThat(showSeatRepository.countByShowIdAndStatus(showId, HELD)).isEqualTo(1);
}
```

---

## 16. Load Testing & Performance

### Scenario: `flash-sale-spike.js`

- 500 seats, high-demand show, waiting room on
- 2,000 customers arrive within 10 seconds, each trying to book 2 random seats (the goal was 5,000: too much for one laptop, see below)
- 10% of payments fail (mock bank)

### What is measured

| Metric | Target | Result |
|---|---|---|
| Double-booked seats | **0** | **0** ✅ |
| Duplicate charges | **0** | **0** ✅ |
| p95 latency `POST /bookings` | < 200 ms | 292 ms ❌ (CPU full) |
| p99 latency seat-map read (300 req/s) | < 100 ms | 14 ms ✅ |
| Error rate (5xx) | < 0.1% | 0 of 18,993 requests ✅ |
| Peak throughput through gateway | — | 765 req/s |
| All 500 seats sold or released after the test | 100% | 100% ✅ |

**Hardware:** one laptop (i5-13450HX, 7.6 GB for Docker) running every service, the databases *and* k6. With 5,000 customers it ran out of memory: most got errors, but the data stayed correct.

**Tuning:** with the old settings the same machine sold **0** of the 500 seats to 2,000 customers. With 1,000 customers and enough seats, 156-310 got tickets before and 880-898 after. Details: [results](docs/load-test-results/README.md), [what was wrong and how it was fixed](docs/stages/08-load-testing.md).

After every sale, `load-test.ps1` audits booking, inventory, payment and the bank's records against each other. The most important check:

```sql
-- must return 0 rows
SELECT seat_id, COUNT(*) FROM booking_item bi
JOIN booking b ON b.id = bi.booking_id
WHERE b.show_id = :showId AND b.status = 'CONFIRMED'
GROUP BY seat_id HAVING COUNT(*) > 1;
```


---

## 17. Observability

Three signals, one Grafana (http://localhost:3000), all linked: a log line links to its trace, a span links to its logs. Started by `dev.ps1 app-up` (or `obs-up`). Details: [docs/stages/07-observability.md](docs/stages/07-observability.md).

### Metrics (Micrometer → Prometheus)

Prometheus scrapes `/actuator/prometheus` on every service every 15 s. Besides the built-in JVM, HTTP (with histogram buckets for p95/p99), Hikari and Kafka consumer metrics, the custom business metrics are:

| Metric | Type | Meaning |
|---|---|---|
| `flashseat_seat_hold_attempts_total{result}` | Counter | `held` / `redis_conflict` (turned away by Lua) / `db_conflict` (Redis and DB disagreed) |
| `flashseat_booking_status_total{status}` | Counter | Bookings that entered each status (counted after commit) |
| `flashseat_saga_duration_seconds{outcome}` | Timer + histogram | Created → CONFIRMED / CANCELLED / EXPIRED / FAILED |
| `flashseat_payment_outcomes_total{result}` | Counter | `succeeded` / `failed` / `unknown` (timeout, 5xx, breaker open) |
| `flashseat_bank_circuit_state{state}` | Gauge | 1 for the breaker's current state |
| `flashseat_outbox_pending` | Gauge | Unpublished outbox rows, per service |
| `flashseat_http_requests_active` / `_waiting` | Gauge | Requests in progress / waiting for a free slot, per service |
| `flashseat_kafka_dead_letters_total{topic}` | Counter | Messages parked on a `-dlt` topic |
| `flashseat_waiting_room_size{show}` / `flashseat_waiting_room_admitted_total{show}` | Gauge / Counter | Queue length, admissions |

### Grafana dashboards (provisioned from files)
1. **FlashSeat - Business:** bookings confirmed, saga p95, bank breaker, outbox backlog, the status funnel, seat-hold outcomes, waiting room, payment outcomes, dead letters
2. **FlashSeat - Services:** up/down timeline, RED (requests/s, 5xx share, p95 latency) per service, heap, threads, Kafka lag, WARN/ERROR logs from Loki

### Tracing (OpenTelemetry → Jaeger)
`spring-boot-starter-opentelemetry` (Micrometer Tracing with the OTel bridge, no Java agent) exports spans over OTLP/HTTP to Jaeger (pinned to 2.20.0: newer versions dropped the API Grafana uses). Trace context travels in HTTP headers, in Kafka headers (Spring Kafka observations), **and through the outbox**: the W3C `traceparent` is stored in a `trace_parent` column and the relay continues that trace when it publishes. One user action = one trace: e.g. "pay" = gateway → booking → outbox → Kafka → payment → bank → Kafka → booking → inventory. A predicate lets traces start only at real entry points (HTTP requests in/out, Kafka messages), so background polling doesn't flood Jaeger.

### Logs (Alloy → Loki)
In Docker the services log one JSON object per line (`logging.structured.format.console=logstash`) with `traceId` and `spanId`. Grafana Alloy reads the container logs through the Docker socket and pushes them to Loki with labels `service` and `level`; `traceId` is structured metadata.

### Alerts (Prometheus rules → Alertmanager → email in Mailpit)
- `ServiceDown`: a service can't be scraped for 1 min
- `HighErrorRate`: > 1% 5xx for 5 min
- `OutboxBacklog`: `flashseat_outbox_pending` > 500 for 2 min
- `KafkaConsumerLag`: > 1000 records for 5 min
- `BankCircuitOpen`: payment's circuit breaker open for 30 s
- `DeadLetters`: any message dead-lettered in the last 10 min

---
## 18. CI/CD Pipeline

### `ci.yml` (every pull request)

```
checkout
 → set up JDK 25 (Maven cache)
 → ./mvnw verify            # unit + Testcontainers integration tests
 → JaCoCo coverage report
 → SonarCloud scan + quality gate
 → build Docker images (Jib or Dockerfile)
 → Trivy image scan (fail on HIGH/CRITICAL)
 → frontend: npm ci, test, build
```

### `cd.yml` (push to `main`)

```
CI steps
 → push images to GHCR tagged with git SHA
 → helm upgrade --install flashseat infra/helm/flashseat \
       -f values-prod.yaml --set image.tag=$SHA
 → smoke test against the deployed gateway
 → (optional) run a short k6 test and post results to the PR
```

---

## 19. Deployment (Kubernetes)

- **Cluster:** k3s on a cloud VM (cheapest), or AWS EKS / Azure AKS (Azure fits since you already know Azure OpenAI)
- **Stateful components:** Postgres, Kafka and Redis via Bitnami Helm charts (or managed: RDS, MSK / Confluent Cloud, ElastiCache)
- **Per service:** Deployment (2+ replicas), Service, ConfigMap, Secret, HPA
- **Autoscaling:** HPA on CPU for the gateway, booking and inventory services; KEDA on Kafka consumer lag (optional)
- **Ingress:** NGINX Ingress + cert-manager (Let's Encrypt TLS)
- **Probes:** `/actuator/health/liveness` and `/actuator/health/readiness`
- **Graceful shutdown:** `server.shutdown=graceful` so in-flight requests and Kafka offsets complete during rollouts
- **Resource limits** set on every container

```bash
helm upgrade --install flashseat infra/helm/flashseat -n flashseat --create-namespace \
  -f infra/helm/flashseat/values-prod.yaml
```

---

## 20. Security

- OAuth2 / OIDC with Keycloak; every service validates JWTs (no trust based on network position alone)
- Role-based access control: `USER`, `ORGANIZER`, `ADMIN` via `@PreAuthorize`
- Users can only read or cancel **their own** bookings (ownership check on `userId` from the token)
- Admission tokens are signed and short-lived; checked at the gateway
- Rate limiting per user and per IP
- Input validation with Jakarta Bean Validation; max 6 seats per booking
- Secrets from environment / Kubernetes Secrets only; `.env` gitignored
- Containers run as a non-root user; images scanned with Trivy
- Dependency updates via Dependabot
- Payment data: no real card data ever touches the system (mock bank only)

---

## 21. Design Decisions & Trade-offs

Each of these has a full ADR in `docs/adr/`.

| Decision | Chosen | Alternative | Why |
|---|---|---|---|
| Saga style | **Orchestration** (booking-service owns the flow) | Choreography | Booking has many states and timeouts; one place to read, debug and test the flow |
| Seat locking | **Redis Lua + DB optimistic lock** | DB `SELECT ... FOR UPDATE` only | Pessimistic DB locks hold connections during spikes; Redis absorbs contention, DB stays the safety net |
| Outbox relay | **Polling with `SKIP LOCKED`** | Debezium CDC | No extra infrastructure; Debezium is the planned upgrade |
| Service discovery | **Kubernetes DNS** | Consul / Eureka | Platform already does it; one less component to run |
| Booking API | **Async (`202 Accepted`) + polling/SSE** | Synchronous until confirmed | Requests return fast under load; client sees progress |
| Delivery guarantee | **At-least-once + idempotent consumers** | Kafka exactly-once transactions | Simpler; works across DB + Kafka boundaries, which Kafka EOS alone doesn't cover |
| Money type | **`long` paise** | `BigDecimal` / `double` | Exact, simple, no rounding errors |
| Monorepo | **Maven multi-module** | Repo per service | Easier for one developer; shared `common-lib`; atomic changes |

---

## 22. Build Roadmap

Build in this order. Each phase ends with something working and committed.

| Phase | Time | Deliverable |
|---|---|---|
| **1. Foundation** | Week 1 | Parent POM, `common-lib`, Docker Compose infra, Keycloak realm, gateway routing + JWT |
| **2. Catalog + Inventory** | Week 2 | Venues, events, shows, seat map API; `show.created` → seat rows; Redis Lua holds; **concurrency test passing** |
| **3. Booking saga** | Weeks 3–4 | Booking service, outbox/inbox, full saga with mock payment, hold expiry sweeper, compensation paths, integration tests |
| **4. Payment + resilience** | Week 5 | Payment service, mock bank, Resilience4j, refunds, idempotency keys, retry topics + DLT |
| **5. Waiting room + rate limiting** | Week 6 | Redis queue, admission tokens, gateway filter, SSE position updates |
| **6. Frontend** | Week 7 | Angular seat map with live updates, checkout with hold timer, waiting room screen |
| **7. Observability** | Week 8 | Prometheus, Grafana dashboards, OpenTelemetry tracing across Kafka, Loki, alerts |
| **8. Load testing** | Week 9 | k6 scenarios, tuning (pool sizes, partitions, caching), results documented |
| **9. Deploy** | Week 10 | Helm charts, CI/CD pipelines, live deployment with TLS, README final pass |

**Minimum viable version (if short on time):** phases 1–4 + 7 + 8. That alone covers the core interview story.

---

## 23. Future Improvements

- Debezium CDC for the outbox
- Avro + Schema Registry for event contracts
- Seat recommendation ("best 4 seats together")
- Dynamic pricing based on demand
- Multi-region read replicas for the catalog
- Bot detection in the waiting room (CAPTCHA, device fingerprinting)
- Chaos testing with Chaos Mesh (kill pods mid-saga, verify no lost bookings)
- AI support assistant (Spring AI) that answers "where is my ticket?" using booking data

---

## License

MIT
