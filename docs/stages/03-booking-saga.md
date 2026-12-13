# Stage 3: Booking saga

**Goal:** a customer can actually book. This needs three services working together with no distributed transaction. FlashSeat must still never sell a seat twice and never keep money it can't turn into a ticket.

- **booking-service** (port 8084, new) is the **saga orchestrator**. It owns the booking and its state machine. It sends commands (`booking.created`, `payment.requested`, `booking.confirm`, `seats.release`, `payment.refund-requested`) and reacts to the replies.
- **Transactional outbox:** every service writes its Kafka messages as rows in its own database, in the same transaction as the business change. A relay then sends them. Catalog's `show.created` moved onto it too, which closes the "dual write" gap noted in Stage 2.
- **Inbox:** every consumer records the event ids it has processed, in the same transaction as the work. A message delivered twice is processed once.
- **inventory-service** now carries out the saga's commands. It holds seats (checking the sale window first), turns holds into bookings, and releases seats. A **hold-expiry sweeper** resets expired holds.
- **Timeouts and compensation:** a booking-timeout sweeper expires bookings nobody finished. Late or surprising replies are compensated: seats are released again, money is refunded.

There is no payment service yet (Stage 4). Until then, you play the bank with `dev.ps1 fake-payment`.

---

## 1. What we built and why

```
BookingPlatform/
├── pom.xml                                     ← + booking-service module, ShedLock version
├── common-lib/src/main/java/dev/flashseat/common/
│   ├── event/Topics.java                       ← every saga topic name
│   ├── event/SagaEvents.java                   ← every saga payload: the contract between services (NEW)
│   ├── event/EventEnvelopes.java               ← read EventEnvelope<T> from JSON (NEW)
│   ├── outbox/OutboxWriter.java                ← write an event row in the caller's transaction (NEW)
│   ├── outbox/OutboxRelay.java                 ← rows → Kafka, FOR UPDATE SKIP LOCKED + ShedLock (NEW)
│   ├── inbox/Inbox.java                        ← process each event once per consumer (NEW)
│   └── messaging/
│       ├── EnableFlashSeatMessaging.java       ← one annotation switches it all on (NEW)
│       ├── MessagingConfiguration.java         ← the beans + the shared Kafka error handler (NEW)
│       └── TopicDeclarations.java              ← declare a service's topics in one bean (NEW)
├── event-catalog-service/
│   ├── ShowService.java                        ← show.created now goes through the outbox
│   ├── messaging/ShowEventPublisher.java       ← DELETED (was "publish after commit")
│   └── db/migration/V2 outbox, V3 shedlock     (NEW)
├── inventory-service/
│   ├── redis/SeatLockScripts.java              ← + markBooked()
│   ├── resources/scripts/hold_seats.lua        ← a seat held by the SAME booking counts as free
│   ├── resources/scripts/mark_booked.lua       ← booked seats' keys stop expiring (NEW)
│   ├── seat/repository/ShowSeatRepository.java ← holdSeats (idempotent), bookSeats, releaseAllOf, countBookedBy
│   ├── seat/repository/SaleWindowRepository.java  (NEW)
│   ├── seat/service/SeatHoldService.java       ← compensating UPDATE instead of setRollbackOnly
│   ├── seat/service/SeatBookingService.java    ← HELD → BOOKED (NEW)
│   ├── seat/service/HoldExpirySweeper.java     ← expired holds → AVAILABLE + seats.released (NEW)
│   ├── seat/service/ShowSeatInitializer.java   ← also stores the sale window
│   ├── messaging/BookingEventsListener.java    ← Kafka adapter + inbox (NEW)
│   ├── messaging/BookingCommandHandler.java    ← inventory's part of the saga (NEW)
│   └── db/migration/V2 outbox+inbox, V3 shedlock, V4 sale window  (NEW)
├── booking-service/                            (NEW MODULE)
│   ├── Dockerfile
│   └── src/main/java/dev/flashseat/booking/
│       ├── config/       BookingProperties, SecurityConfig, KafkaConfig
│       ├── domain/       Booking, BookingStatus, BookingItem, BookingHistoryEntry
│       ├── repository/   BookingRepository
│       ├── service/      BookingService            ← the HTTP commands
│       ├── api/          BookingController (+ dto)
│       └── saga/         BookingSaga, SagaEventsListener, SagaMessages, BookingTimeoutSweeper
├── infra/docker/docker-compose.yml             ← + booking-service
└── scripts/dev.ps1                             ← + book, fake-payment
```

### 1.1 The saga, end to end

```
 Client          booking-service                 inventory-service             (payment, Stage 4)
   │ POST /bookings    │                                 │                              │
   │──────────────────►│ PENDING + outbox(booking.created)                              │
   │◄── 202 ───────────│────── booking.created ─────────►│ Lua hold + UPDATE → HELD     │
   │                   │◄───── seats.held (prices) ──────│                              │
   │                   │ SEATS_HELD                      │                              │
   │ POST /{id}/pay    │                                 │                              │
   │──────────────────►│ PAYMENT_PENDING ─────────── payment.requested ────────────────►│
   │◄── 202 ───────────│◄──────────────────────────── payment.succeeded ───────────────│
   │                   │ CONFIRMING ── booking.confirm ─►│ HELD → BOOKED                │
   │                   │◄───── seats.booked ─────────────│                              │
   │                   │ CONFIRMED ── booking.confirmed ──► (notification, later stage) │
```

**Why orchestration (one service in charge) and not choreography (each service reacts to the others' events)?** A booking has many states and several timeouts. With an orchestrator, the whole flow is in one class (`BookingSaga`), it can be tested in one place, and "where is booking X stuck?" has one answer: its status. Choreography spreads the flow across services, and nobody owns the timeouts.

**Why 202 Accepted?** When POST /bookings returns, the seats aren't held yet: inventory decides that a few milliseconds later. The API says so honestly. The client follows the `Location` header (GET /api/bookings/{id}). Stage 5 adds live updates over SSE.

### 1.2 The state machine (`BookingStatus`, `Booking`)

```
PENDING ──seats.held──► SEATS_HELD ──/pay──► PAYMENT_PENDING ──payment.succeeded──► CONFIRMING ──seats.booked──► CONFIRMED
   ├─hold-failed─► FAILED  ├─/cancel─► CANCELLED  ├─payment.failed─► CANCELLED               └─book-failed─► FAILED (+refund)
   ├─/cancel─► CANCELLED   └─timeout─► EXPIRED    └─timeout─► EXPIRED (+refund if paid later)
   └─timeout─► EXPIRED
```

- The allowed transitions are one table in `BookingStatus`. `Booking` has no setters: every change is a named method (`seatsHeld`, `cancel`, ...) that goes through `moveTo()`. That method checks the table and writes a `booking_history` row. An illegal transition throws: it means some code forgot to check the status, which is a bug.
- **CONFIRMING is new** (the README's first draft didn't have it). It's the moment after the money is taken but before inventory has made the seats BOOKED. It needs its own status because the timeout sweeper must never expire a paid booking.
- **`@Version Long version`**: the customer (HTTP) and the saga (Kafka) can change the same booking at the same moment, e.g. "cancel" and "seats.held". With optimistic locking, the second commit fails instead of silently overwriting the first. On the Kafka side the error handler retries, and the retry sees the new state. On the HTTP side the client gets a 409. It's a `Long`, not a `long`: with our own UUID ids, Spring Data uses `version == null` to know the entity is new, so `save()` does a plain INSERT.
- `BookingItem` is an `@Embeddable` record in an `@ElementCollection` (table `booking_item`): a value with no life of its own. `total_paise` is NULL until inventory replies. **Prices always come from inventory, never from the client.**

### 1.3 Transactional outbox (common-lib `OutboxWriter`, `OutboxRelay`)

**The problem ("dual write"):** a service must update its database AND publish to Kafka. These are two systems, and nothing makes the pair atomic. If you publish first and the DB commit then fails, you've announced something that didn't happen. If you commit first and crash before publishing, the event is lost forever. Stage 2's "publish after commit" had exactly this second gap.

**The fix:** don't publish. `OutboxWriter.write()` INSERTs the event into the `outbox_event` table, **in the caller's transaction** (`Propagation.MANDATORY` throws if there is none). The business change and the event are committed together, or neither is.

`OutboxRelay` then copies committed rows to Kafka, every 200 ms:

1. `SELECT ... WHERE published_at IS NULL ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED` (ordered by the BIGSERIAL id = insertion order).
2. Send all of them to Kafka, then wait for each acknowledgement **in order**. Stop at the first failure.
3. `UPDATE ... SET published_at = now() WHERE id = ANY(?)` for the acknowledged ones only. Then commit.

- **At-least-once:** if the relay crashes after Kafka acknowledged but before the UPDATE commits, those rows are sent again. That's why every consumer needs the inbox.
- **Several instances:** `@SchedulerLock` (ShedLock: a lock row in the `shedlock` table) runs the relay on one instance at a time. `SKIP LOCKED` is the second line of defence: rows locked by another relay are skipped, never waited on.
- **Order:** one booking's events keep their order. They're written in order, sent in id order, and all keyed by bookingId, so they land on one partition per topic.
- Published rows are deleted after a day (`deletePublishedEvents`).

### 1.4 Inbox (common-lib `Inbox`)

```sql
INSERT INTO processed_event (event_id, consumer, processed_at) VALUES (?, ?, ?)
ON CONFLICT (event_id, consumer) DO NOTHING
-- 1 row → first time: run the work      0 rows → duplicate: skip
```

The INSERT and the work run in **one transaction**. If the work fails, the "processed" record rolls back with it, and the redelivered message is processed normally. Two copies arriving at the same time are also safe: the second INSERT waits on the first one's row lock, then sees the conflict.

The consumer name is part of the key (e.g. `booking.payment.succeeded`), so one event can be processed once by each of several consumers.

The listeners (`SagaEventsListener`, `BookingEventsListener`) stay thin: parse the envelope with `EventEnvelopes.read`, then `inbox.processOnce(eventId, consumer, () -> handler...)`.

### 1.5 booking-service, file by file

| File | What it does |
|---|---|
| `BookingService` | The HTTP commands. `create` validates (max 6 seats, no duplicates), saves PENDING and writes `booking.created`. `pay` is allowed only in SEATS_HELD and only while at least `payment-cutoff` (30 s) of hold time is left. `cancel` is allowed only before payment starts; cancelling twice returns the same result. Each method is `@Transactional`: the booking change and its outbox message commit together. |
| `findVisible()` | Owner or admin. Anyone else gets **404, not 403**: a 403 would confirm the booking exists. |
| `BookingSaga` | One method per reply. **Rule 1:** check the current status before acting, because replies arrive late, twice, or in a surprising order (Kafka orders messages within one partition of ONE topic, never across topics). **Rule 2:** money that can't buy anything goes back (refund). |
| `SagaMessages` | Everything the service sends, in one place, always keyed by bookingId. |
| `BookingTimeoutSweeper` | Every 10 s (ShedLock): SEATS_HELD/PAYMENT_PENDING past the hold deadline, or PENDING for longer than 120 s (inventory never answered) → EXPIRED + `seats.release` + `booking.cancelled`. **One transaction per booking**, re-checking the status inside it. If a reply changes the booking at the same moment, `@Version` lets one side win cleanly and the sweeper moves on. |
| `BookingRepository.findTimedOut` | Fetches ids only, using two **partial indexes** (`WHERE status IN (...)`). They contain only the few unfinished bookings, so they stay tiny. |
| `V1__create_booking.sql` | booking, booking_item, booking_history (the audit trail). CHECK constraints on status and amount. |

**The tricky cases `BookingSaga` handles:**

| Situation | What happens |
|---|---|
| Customer cancels while PENDING; inventory's `seats.held` arrives afterwards | Release **again**. The cancel's `seats.release` may have reached inventory *before* `booking.created` (different topics, no ordering), so it released nothing. |
| `payment.succeeded` on PAYMENT_PENDING, but the hold has already expired (sweeper hasn't run yet) | EXPIRED + release + refund |
| `payment.succeeded` on EXPIRED / CANCELLED / FAILED | Refund (the README's "payment after the hold expired" edge case) |
| A second `payment.succeeded` with a *different* paymentId on a paid booking | Refund the duplicate charge |
| The same reply delivered twice (same eventId) | The inbox skips it. Tested: exactly one refund. |
| `seats.book-failed` (paid, but a seat was lost) | FAILED + refund |

### 1.6 inventory-service changes

- **`BookingCommandHandler`:** `booking.created` → check the sale window → hold → `seats.held` (prices and `heldUntil` come from the seat rows) or `seats.hold-failed` with a reason: `SEATS_UNAVAILABLE`, `SALE_NOT_OPEN`, `SALE_CLOSED`, `UNKNOWN_SHOW` or `INVALID_REQUEST`. **A business "no" is a reply, not an exception.** Exceptions are kept for technical failures, where a retry can help.
- **Holds are idempotent per booking.** In `hold_seats.lua` and `holdSeats`, a seat already held by the *same* booking counts as free. So re-processing a command for the same booking succeeds again instead of failing against its own hold.
- **Compensating UPDATE instead of `setRollbackOnly()`.** The hold now runs *inside* the inbox transaction. Marking that transaction rollback-only would also throw away the `seats.hold-failed` reply and the inbox record, and the commit would fail with `UnexpectedRollbackException`. So a partial hold is undone explicitly (`releaseSeats`) in the same transaction.
- **`SeatBookingService.confirm`:** `bookSeats` (HELD by this booking → BOOKED), then `countBookedBy == n` decides success. Counting the result instead of the UPDATE's row count makes a repeated confirm succeed. On failure, `releaseAllOf` gives back whatever the booking still had, and booking refunds.
- **`mark_booked.lua`:** once seats are BOOKED, their Redis keys stop expiring (`SET` without `EX`). Without this, after 7 minutes every request for a sold seat would get past Redis and cost a database round trip.
- **`HoldExpirySweeper`:** one CTE statement picks expired holds (`FOR UPDATE SKIP LOCKED`, oldest first, 500 at a time) and resets them; `RETURNING` says which rows changed. One `seats.released` event per (show, booking). Correctness doesn't depend on the sweeper, because expired holds already count as free. It keeps the table tidy and lets the seat map update live (Stage 5).
- **Sale window:** `show.created` already carried `saleOpensAt`/`saleClosesAt`. Inventory now stores them (`show_sale_window`) and refuses holds outside the window.

### 1.7 Tests (85 in total, all run by `mvn verify`)

| Test | Proves |
|---|---|
| `BookingTest` (6, unit) | State machine: happy path and its history, illegal transitions throw and leave no trace, a paid booking can't expire, the expiry boundary |
| `BookingSagaIT` (11) | Happy path to CONFIRMED; hold failed; payment failed → release; **payment after expiry → exactly one refund despite a duplicate delivery**; book-failed → refund; PENDING timeout; cancel rules; late hold after cancel → second release; 404 for strangers, visible to admins; validation (422/400/401) |
| `BookingCommandsIT` (10) | Inventory's replies with prices; seats taken → nothing held (all or nothing); sale not open / unknown show; 7 seats → INVALID_REQUEST reply (not endless retries); a duplicate command → one reply; re-holding your own seats; confirm → BOOKED + Redis TTL −1; confirm after losing a seat → book-failed and nothing kept; release; sweeper |
| `SeatHoldServiceTest` | Updated: a partial DB hold is undone with `releaseSeats` |
| Stage 1–2 tests | Unchanged and still green (including the 500-thread concurrency test) |

In the ITs, **the test plays the other services**: it reads what the service sent (`TopicProbe`: its own consumer group, filtering by key) and publishes the replies. Timeouts are shortened with test properties (sweep every 500 ms, 1 s payment cutoff), so expiry is tested in seconds.

---

## 2. Run it (Windows)

### 2.1 Build and test

```powershell
.\mvnw.cmd clean verify          # or: .\scripts\dev.ps1 test   (Docker must be running: Testcontainers)
```

### 2.2 Book a seat, end to end

```powershell
.\scripts\dev.ps1 app-up                      # build + start infra and all 4 services
.\scripts\dev.ps1 status                      # wait until every service is (healthy)
.\scripts\dev.ps1 seed                        # prints a Show id
.\scripts\dev.ps1 book <showId>               # user1: 2 seats → SEATS_HELD → pay → PAYMENT_PENDING
.\scripts\dev.ps1 fake-payment <bookingId>    # bank says yes → CONFIRMED
```

Verified result: `Booking ... is now CONFIRMED`, and the seat map shows `498 available, 0 held, 2 booked`.

Try the other paths:

```powershell
.\scripts\dev.ps1 book <showId>
.\scripts\dev.ps1 fake-payment <bookingId> failed   # → CANCELLED, seats AVAILABLE again
```

Let a hold expire: `book`, then wait 7 minutes. The booking becomes EXPIRED (booking's sweeper), and inventory's sweeper resets the seats and publishes `seats.released`. Then `fake-payment <bookingId>`: the booking stays EXPIRED and a `payment.refund-requested` message appears in Kafka UI.

### 2.3 Look around

- **Kafka UI** (http://localhost:8089): topics `booking.created`, `seats.held`, `payment.requested`, `booking.confirm`, `seats.booked`, `booking.confirmed`, ... Open a message to see the envelope. The key is the bookingId.
- **A booking's audit trail:**
  ```powershell
  docker exec flashseat-postgres-1 psql -U flashseat -d booking_db -c "SELECT from_status, to_status, reason, at FROM booking_history WHERE booking_id = '<bookingId>' ORDER BY id"
  ```
- **The outboxes are empty** (everything was sent):
  ```powershell
  docker exec flashseat-postgres-1 psql -U flashseat -d booking_db -c "SELECT count(*) FILTER (WHERE published_at IS NULL) AS unsent FROM outbox_event"
  ```
- **Sold seats in Redis never expire:** `docker exec flashseat-redis-1 redis-cli TTL "seat:hold:{<showId>}:<seatId>"` → `-1`.
- Swagger UI: http://localhost:8084/swagger-ui.html (get a token with `.\scripts\dev.ps1 token user1`).

### 2.4 Troubleshooting

| Symptom | Cause / fix |
|---|---|
| `book` ends with `FAILED: UNKNOWN_SHOW` | The show was created before Stage 3, so inventory has no sale window for it. Run `seed` again for a new show. |
| `book` hangs at "waiting for inventory" | Check `.\scripts\dev.ps1 logs inventory-service`. Also look at `outbox_event` in booking_db: rows with `published_at IS NULL` mean the relay can't reach Kafka. |
| `fake-payment`: `service "kafka" is not running` | Infra isn't up: `.\scripts\dev.ps1 infra-up`. |
| `/pay` returns 409 `hold-expiring` | Less than 30 s of the 7-minute hold were left. Start a new booking. |
| `/pay` or `/cancel` returns 409 `concurrent-modification` | A saga reply changed the booking at the same moment (optimistic locking). Read the booking again and retry if it still makes sense. |
| Booking stays `CONFIRMING` | Inventory hasn't answered `booking.confirm`. Check that inventory-service is healthy: the message waits in Kafka and is processed when it's back. |
| `Giving up on message ...` in a log | A message failed 4 times (or wasn't JSON) and was skipped. Stage 4 sends these to a dead-letter topic instead. |

---

## 3. Check your understanding (interview questions)

1. **What is the dual-write problem, and how does the transactional outbox solve it? What does it NOT solve?**
   You can't update a database and a broker atomically. The outbox writes the event as a row in the same DB transaction, and a relay publishes it later. It doesn't give exactly-once delivery: the relay can send a row twice (crash after the ack, before marking it sent). Consumers must therefore be idempotent.
2. **Why `FOR UPDATE SKIP LOCKED` in the relay, if ShedLock already runs it on one instance?**
   Defence in depth. A ShedLock lock can expire while a slow run is still going (`lockAtMostFor`). SKIP LOCKED makes a second relay skip the rows the first one is working on, instead of waiting or sending them twice.
3. **How do you make a Kafka consumer idempotent?** The inbox table: insert `(event_id, consumer)` with `ON CONFLICT DO NOTHING`, in the same transaction as the work. Zero rows inserted means it's a duplicate. Where possible, also make the operation itself idempotent, e.g. re-holding your own seats succeeds and confirm checks the end state.
4. **Orchestration vs choreography: why did you choose orchestration?** Many states and timeouts. One owner of the flow means one place to read it, test it, and see where a booking is stuck. The cost is a central service, and the orchestrator must handle every reply defensively.
5. **Kafka guarantees order. Why does `BookingSaga` still check the status before every step?** Order is only guaranteed within one partition of one topic. `seats.held` and `seats.release` are different topics, so a cancel's release can overtake the hold. Replies can also be duplicated or late (after a timeout). Every handler asks "is this still relevant?", then applies, ignores or compensates.
6. **What is a compensating action? Give three from this project.** An action that semantically undoes an earlier committed step, since a distributed transaction can't be rolled back. `seats.release` after a failed payment, a refund after a payment that came too late, and a second release after a late hold.
7. **A payment succeeds after the hold expired. Walk through what happens.** The booking is EXPIRED (or gets expired now, if the sweeper hasn't run). The seats are released, `payment.refund-requested` is sent, and the history records it. If the reply is delivered twice, the inbox makes sure only one refund is requested.
8. **Why did you replace `setRollbackOnly()` with a compensating UPDATE in `SeatHoldService`?** The hold now runs inside the inbox transaction. Rollback-only would mark the whole outer transaction, losing the failure reply and the inbox record, and the commit would throw `UnexpectedRollbackException`. The message would be retried forever instead of answered.
9. **Why is there a CONFIRMING status?** Between "money taken" and "seats BOOKED", the booking must be protected from the timeout sweeper. A paid booking must never expire. Inventory accepts a slightly late confirm as long as the seats are still held by this booking. If they aren't, `seats.book-failed` leads to a refund.
10. **Two things change the same booking at once (customer cancels, `seats.held` arrives). What happens?** Both load version N. The first commit wins and makes it N+1. The second fails with an optimistic-lock exception: a 409 for the HTTP request, or a rollback and redelivery for the Kafka message. The retry then sees the new state and acts on it, e.g. a late hold on a cancelled booking is released.

---

## 4. What's next: Stage 4

- **payment-service** (8085) consumes `payment.requested`, calls **mock-bank** (8090) through Resilience4j (timeout, retry with backoff, circuit breaker), and replies with `payment.succeeded` / `payment.failed`. It also handles `payment.refund-requested`. `fake-payment` retires.
- **Idempotency keys** on `POST /bookings` and `POST /payments`.
- **Retry topics + dead-letter topic** instead of "log and skip".
- The test cards: declined, 5 s delay (timeouts/retries), and "charged but response lost" (the refund edge case).
- Cancelling a CONFIRMED booking with a refund.
