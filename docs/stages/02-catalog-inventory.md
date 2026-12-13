# Stage 2: Event catalog + inventory

**Goal:** the first two business services, connected by the first Kafka event.

- **event-catalog-service** (port 8081): admins create venues with seat layouts. Organizers create events and shows with prices.
- When a show is created, the catalog publishes **`show.created`**. **inventory-service** (port 8083) consumes it and creates one `show_seat` row per seat.
- Inventory serves the public **seat map** and contains the code that **holds seats** without ever giving one seat to two bookings: a Redis Lua script plus a conditional database update.
- **The concurrency test:** 500 threads try to hold the same seat at the same moment, and exactly one wins.

Nobody can book yet: holds are triggered by the booking saga in Stage 3. In this stage the hold logic is proven by tests.

---

## 1. What we built and why

```
BookingPlatform/
├── pom.xml                                   ← + the 2 new modules, springdoc version, Failsafe switched on
├── common-lib/src/main/java/dev/flashseat/common/
│   ├── event/EventEnvelope.java              ← wrapper around every Kafka message (NEW)
│   ├── event/ShowCreated.java                ← show.created payload (NEW)
│   ├── event/Topics.java                     ← topic name constants (NEW)
│   ├── security/KeycloakJwt.java             ← one shared JWT→Authentication recipe (NEW)
│   ├── security/CurrentUser.java             ← "who is calling", for the service layer (NEW)
│   ├── error/ForbiddenException.java         ← 403 for ownership checks (NEW)
│   ├── error/GlobalExceptionHandler.java     ← FIXED: client mistakes were 500s
│   └── autoconfigure/CommonAutoConfiguration.java  ← Clock bean (NEW)
├── event-catalog-service/
│   ├── Dockerfile
│   └── src/main/
│       ├── java/dev/flashseat/catalog/
│       │   ├── config/        SecurityConfig, KafkaTopicsConfig
│       │   ├── venue/         domain (Venue, Section, Seat), repository, service, api (+dto)
│       │   ├── event/         domain (Event, EventCategory), repository, service, api (+dto)
│       │   ├── show/          domain (Show, ShowPrice, ShowStatus), repository, service, api (+dto)
│       │   ├── messaging/     ShowEventPublisher   ← sends show.created after commit
│       │   └── common/        PageResponse
│       └── resources/  application.yml, db/migration/V1__create_catalog_tables.sql
├── inventory-service/
│   ├── Dockerfile
│   └── src/main/
│       ├── java/dev/flashseat/inventory/
│       │   ├── config/        SecurityConfig, KafkaConfig, InventoryProperties
│       │   ├── redis/         SeatLockScripts      ← Layer 1: Redis Lua
│       │   ├── seat/domain/   ShowSeat, ShowSeatId, SeatStatus
│       │   ├── seat/repository/ ShowSeatRepository ← Layer 2: conditional UPDATEs
│       │   ├── seat/service/  SeatHoldService, ShowSeatInitializer, SeatMapService
│       │   ├── seat/api/      SeatMapController (+dto)
│       │   └── messaging/     ShowEventsListener   ← consumes show.created
│       └── resources/  application.yml, scripts/hold_seats.lua, scripts/release_seats.lua,
│                       db/migration/V1__create_show_seat.sql
├── api-gateway/…/SecurityConfig.java         ← GET /api/venues/** now public
├── infra/docker/docker-compose.yml           ← + the 2 services (profile "app")
└── scripts/dev.ps1                           ← + "seed" command
```

### 1.1 How the pieces talk

```mermaid
sequenceDiagram
    participant A as admin1 / organizer1
    participant GW as Gateway :8080
    participant C as Catalog :8081
    participant K as Kafka
    participant I as Inventory :8083
    participant DB as inventory_db

    A->>GW: POST /api/venues (ADMIN)
    GW->>C: forward (JWT checked twice)
    A->>GW: POST /api/events, POST /api/events/{id}/shows (ORGANIZER)
    GW->>C: forward
    C->>C: save show (transaction commits)
    C-->>K: show.created {showId, 500 seats + prices}  (after commit)
    K-->>I: show.created
    I->>DB: INSERT 500 show_seat rows ON CONFLICT DO NOTHING
    A->>GW: GET /api/shows/{id}/seats (public)
    GW->>I: forward
    I-->>A: seat map (500 AVAILABLE)
```

### 1.2 common-lib additions

**`EventEnvelope<T>`**: every Kafka message has the same outer shape: `eventId`, `eventType`, `aggregateId`, `occurredAt`, `traceId`, `version` and `payload`. Consumers can log, deduplicate and route a message without understanding its payload. `version` lets the payload format change later without breaking old consumers. `traceId` stays `null` until Stage 7 (OpenTelemetry).

**`ShowCreated`**: the payload carries **every seat**: id, section, row, number, x/y and price. The reason is **database-per-service**: inventory may not read catalog's tables. If it called catalog over HTTP instead, inventory would break whenever catalog was down. So the event is self-contained, and inventory keeps its own copy (a *read model*). Size: about 200 bytes per seat, so 500 seats is roughly 100 KB, well under Kafka's 1 MB default limit. That's why `VenueService` caps a venue at 2,000 seats. (A 50,000-seat stadium would need another design, for example sending only ids and letting inventory fetch the layout once.)

**`Topics`**: topic names as constants. A typo becomes a compile error, not a consumer silently waiting on the wrong topic.

**`KeycloakJwt` + `CurrentUser`**: the gateway's JWT recipe (roles from `realm_access`, name from `preferred_username`) moved here, so the gateway and every service share one copy. `CurrentUser` is a tiny record (`userId`, `username`, `admin`) built from the token in the controller. Services take this record, not Spring Security types, which keeps them easy to unit test. **Ownership is stored as `userId` (the token's `sub`), never the username**: usernames can change, `sub` never does.

**`GlobalExceptionHandler` fix (important).** The Stage 1 version had a catch-all `@ExceptionHandler(Exception.class)`. It also caught Spring MVC's *own* exceptions for client mistakes, so all of these became **500 "Something went wrong"**:

| Request | Should be | Was |
|---|---|---|
| `GET /api/events/not-a-uuid` | 400 | 500 |
| malformed JSON body | 400 | 500 |
| `DELETE` on a POST-only URL | 405 | 500 |
| `@PreAuthorize` denied | 401/403 | 500 |

The fix has two parts:
1. Extend Spring's **`ResponseEntityExceptionHandler`**, which already maps every standard MVC exception to the correct 4xx ProblemDetail. We override only `handleMethodArgumentNotValid`, to keep our per-field `errors` map.
2. **Rethrow security exceptions**. Throwing from an `@ExceptionHandler` sends the exception back up to Spring Security's `ExceptionTranslationFilter`, which knows the difference that matters: anonymous → 401, logged in without permission → 403.

`GlobalExceptionHandlerMvcTest` proves each case through real Spring MVC.

Note the `<optional>true</optional>` on `spring-webmvc` in common-lib's POM. If Spring MVC leaked into the gateway's classpath, Spring Boot would start the gateway as a *servlet* app instead of a reactive one.

**`Clock` bean**: code that calls `Instant.now()` can't be tested at a chosen time. Code that asks an injected `Clock` can: `SeatHoldServiceTest` uses `Clock.fixed(...)` to check that holds expire exactly 420 s later.

### 1.3 event-catalog-service

**Schema (`V1__create_catalog_tables.sql`)**: `venue → section → seat`, `event`, `show`, `show_price`. Some notes:
- Money is `BIGINT` paise, with `CHECK (price_paise > 0)`.
- `show` has a `CHECK` that the sale window is sane. The service validates this too, and the database is the last line of defence.
- Flyway runs each `V<n>__*.sql` once and checksums it. **Never edit a migration that has run anywhere: add `V2__…`.**
- `ddl-auto: validate`: Hibernate doesn't create tables. It only checks that the entities match the tables Flyway made, and refuses to start on a mismatch.

**Venue = aggregate root.** You don't create seats directly. You call `venue.addSection("Gold", ["M","N"], 25)`, and the section generates its seats with grid positions (`x` = column, `y` = row index across the whole venue, so later sections are drawn behind earlier ones). Saving the venue cascades to sections and seats. `jdbc.batch_size: 50` + `order_inserts` send the 500 seat INSERTs in batches of 50, not 500 round trips.

**JPA choices to be able to explain:**
- `@ManyToOne(fetch = LAZY)` everywhere. JPA's default for `@ManyToOne` is EAGER, which quietly adds joins and queries.
- `open-in-view: false`: no DB connection held for the whole HTTP request. All loading happens inside `@Transactional` service methods, which return DTOs.
- `default_batch_fetch_size: 50`: when lazy collections are touched in a loop (seats of 3 sections), Hibernate loads them with one `IN (...)` query instead of N queries.
- `@EntityGraph(attributePaths = "venue")` on `findByEventIdOrderByStartsAt` fetches each show's venue in the same query (N+1 avoided).
- `ShowPrice` is a **record** used as an `@Embeddable` in an `@ElementCollection`: a value with no identity of its own.
- `@Enumerated(EnumType.STRING)`: `ORDINAL` stores 0, 1, 2… and silently changes meaning if a constant is inserted in the middle.

**DTOs, mapped by hand.** Requests and responses are records, separate from entities. The API doesn't change when a table does, and JSON serialization can't trigger lazy loading or loop on venue→section→venue. I skipped MapStruct and Lombok (both listed in the README): records remove most boilerplate, and hand-written mapping is a few visible lines you can explain line by line.

**Validation** in two layers:
- Bean Validation annotations on the request records (`@NotBlank`, `@Size`, `@Pattern("[A-Z]{1,3}")` on each row label via `List<@Pattern… String>`) give **400** with a per-field `errors` map.
- Rules that compare several fields live in the service and give **422**: row labels unique across the venue, every section priced exactly once, sale window before show start.

A venue id that doesn't exist *in the request body* is a 422 (`unknown-venue`). An event id that doesn't exist *in the URL* is a 404. The URL identifies the resource; the body is just input.

**Jackson 3 surprise (found by the tests).** Jackson 3 switched on `FAIL_ON_NULL_FOR_PRIMITIVES` by default. A request that *omits* a field mapped to a `boolean`/`long`/`int` fails as a vague "400 Failed to read request". So request fields that are optional, or need a clear error, use wrapper types (`Boolean highDemand`, `@NotNull Long pricePaise`, `@NotNull Integer seatsPerRow`).

**Security (`SecurityConfig`)**: role rules by URL, all in one place. GET is public. `POST /api/venues` needs ADMIN. `POST /api/events` and `/api/events/*/shows` need ORGANIZER or ADMIN. **Ownership** ("is this *your* event?") needs the database, so `ShowService` checks it and throws `ForbiddenException` (`not-event-owner`). Admins may add shows to any event.

**Publishing `show.created` (`ShowService` + `ShowEventPublisher`)**:
1. `ShowService.create` saves the show and calls `applicationEventPublisher.publishEvent(showCreated)`. This is an in-memory Spring event, still inside the transaction.
2. `ShowEventPublisher.onShowCreated` is a `@TransactionalEventListener(phase = AFTER_COMMIT)`. It runs only if the commit succeeded, so we never announce a show that was rolled back.
3. It wraps the payload in an `EventEnvelope`, serializes it with Jackson, and sends it as a **plain JSON string**, keyed by `showId`.

Why plain strings and not Spring's `JsonSerializer`? That one adds `__TypeId__` headers containing Java class names, which ties the consumer to the producer's package structure.

> ⚠️ **The known gap (the "dual write" problem):** the DB commit and the Kafka send are two systems. If the service crashes, or Kafka is down, in the instant after the commit, the show exists but `show.created` is lost, and the show never gets bookable seats. Today that's logged loudly (`FAILED to publish show.created for show …`). **Stage 3 fixes this properly with the transactional outbox:** the event is written to an `outbox_event` table *in the same transaction* as the show, and a relay keeps sending it until Kafka confirms. Knowing this gap, and how the outbox closes it, is a classic interview topic.

**Topics are created on purpose.** Our Kafka has auto-creation off, so `KafkaTopicsConfig` declares `show.created` as a `NewTopic` bean (6 partitions). Boot's `KafkaAdmin` creates it at startup, or does nothing if it exists. Inventory declares the same topic, so start order doesn't matter.

### 1.4 inventory-service

**Schema (`V1__create_show_seat.sql`)**: one row per (show, seat). Notes:
- Next to the README's columns (`status`, `booking_id`, `held_until`, `version`), it has a **copy** of `section_name`, `row_label`, `seat_number`, `x`, `y`, `price_paise` from the event. That's why one query can draw the whole seat map. The copy can't go stale, because a venue's layout never changes once shows exist.
- Two `CHECK` constraints make illegal states impossible: an `AVAILABLE` seat has no `booking_id`, and a `HELD` seat must have both a `booking_id` and a `held_until`.
- A **partial index** `ON show_seat (held_until) WHERE status = 'HELD'` contains only held rows, so it stays tiny. Stage 3's expiry sweeper will use it.

**Consuming `show.created` (`ShowEventsListener` → `ShowSeatInitializer`)**:
- The listener is a thin adapter: it parses the JSON (a `TypeReference` keeps the generic type `EventEnvelope<ShowCreated>` that Java erases at runtime) and hands off to the service.
- `ShowSeatInitializer` inserts all rows with one JDBC batch, `INSERT … ON CONFLICT (show_id, seat_id) DO NOTHING`, in one transaction.
- **Idempotent by design.** Kafka delivers *at least once*, so after a crash or rebalance the same message can arrive twice. The primary key makes the second delivery a no-op. No inbox table is needed for this consumer; Stage 3 adds one for consumers whose effects aren't naturally idempotent.
- `auto-offset-reset: earliest`: on inventory's very first start, read the topic from the beginning, so shows created earlier aren't missed.
- **Error handling (`KafkaConfig.kafkaErrorHandler`)**: retry 3× (1 s apart) for temporary problems, but *don't* retry a message that isn't valid JSON, since it will never parse. After that, log it and move on, so one bad message can't block its partition forever (a "poison pill"). Stage 4 replaces "log and move on" with retry topics and a dead-letter topic.

**The seat map (`GET /api/shows/{showId}/seats`)**: public. It returns every seat with section, row, number, x/y, price and status, plus counts. It does **not** expose `bookingId` or `heldUntil`, because other customers don't need to know who holds a seat. A `HELD` seat whose hold has run out is shown as `AVAILABLE` (`ShowSeat.effectiveStatus`). The hold logic treats it the same way, so what you see is what you can get.

### 1.5 Holding seats: the core of the project (`SeatHoldService`)

```
hold(showId, [seat1, seat2], bookingId)
   │
   ├─ validate: 1..6 seats, no duplicates
   │
   ├─ LAYER 1  Redis Lua script (atomic, all-or-nothing, TTL 420 s)
   │     any seat already held? ── yes ──► return false   (99% of losers stop here, in microseconds)
   │     no → SET all keys = bookingId
   │
   ├─ LAYER 2  Postgres, in a transaction
   │     UPDATE show_seat SET status='HELD', booking_id=…, held_until=now+420s, version=version+1
   │      WHERE show_id=… AND seat_id IN (…)
   │        AND (status='AVAILABLE' OR (status='HELD' AND held_until < now))
   │     rows updated == seats requested? ── yes ──► return true
   │     no → roll back
   │
   └─ finally: if layer 2 didn't succeed (refused OR threw) → release our Redis keys, return false
```

**Layer 1: `hold_seats.lua` (via `SeatLockScripts`).** Redis runs a Lua script **atomically**: no other client's command runs in between. If Java did "check if free, then set" as two commands, two users could both see "free" and both set it. The script checks *all* keys first and writes only if all are free, so a conflict on seat 3 can't leave seats 1–2 half-held.

The key is `seat:hold:{<showId>}:<seatId>`. The `{…}` is a **Redis Cluster hash tag**: only the part inside the braces decides which cluster node stores the key, so all of a show's seats land on one node. That's required, because a Lua script may only touch keys on one node. On our single Redis it changes nothing, but the design already works on a cluster.

**Layer 2: the conditional UPDATE (`ShowSeatRepository.holdSeats`).** It's a *compare-and-set* in one SQL statement. While updating, Postgres locks each row. If another transaction changed the row meanwhile, Postgres waits and **re-checks the WHERE clause** against the new values (READ COMMITTED behaviour). Two transactions therefore can't both match the same seat. The service compares the row count with the number requested; fewer means some seat was taken, so `tx.setRollbackOnly()` undoes the rows it did update. That keeps it all-or-nothing, like the script.

Why have both layers?
- **Redis absorbs the spike.** 499 of 500 requests are turned away without a DB connection. If they all hit Postgres, they would queue on row locks and drain the connection pool (10 connections by default) for everyone.
- **Postgres is the truth.** If Redis lost a hold (restart without persistence, failover, someone ran `FLUSHALL`), Redis would let a second booking through, and the database still refuses. `databaseRefusesDoubleHoldEvenIfRedisLostTheHold` tests exactly that.

`@Version` on `ShowSeat` is optimistic locking for the cases where Hibernate updates a loaded entity: it adds `WHERE version = ?` and throws if the row changed since it was read. Our bulk UPDATEs bump `version` by hand, so both styles of write stay consistent.

**`TransactionTemplate` instead of `@Transactional`.** It puts the transaction boundary visibly around *only* the DB part. No DB transaction is open while we talk to Redis. It also avoids the classic self-invocation trap (`@Transactional` on a method called from inside the same class is silently ignored, because the call doesn't go through Spring's proxy).

**Releasing (`release_seats.lua` + `releaseSeats`)** only frees seats still owned by the given booking. Picture this: booking A's hold expires, booking B holds the seat, then a late "release A" arrives. A blind `DEL` would free B's seat. The owner check makes late and duplicate releases harmless.

**Expired holds** don't need the sweeper (Stage 3) to be re-holdable: the Redis key has expired by itself, and the DB condition accepts `HELD AND held_until < now`.

### 1.6 Tests (58 in total, all run by `mvn verify`)

Two kinds of tests, two Maven plugins (switched on in the parent POM):
- **Surefire** runs `*Test` classes: fast, no Docker.
- **Failsafe** runs `*IT` classes: they start real containers with **Testcontainers**.

`TestcontainersConfiguration` declares the containers as Spring beans with `@ServiceConnection`, so Boot wires their random ports into `spring.datasource.*`, `spring.kafka.*` and `spring.data.redis.*` itself. They use the same images as docker-compose.yml. An in-memory H2 database would *not* reproduce Postgres's row-locking behaviour, which is exactly what we're testing.

| Test | What it proves |
|---|---|
| `SeatHoldConcurrencyIT.onlyOneUserCanHoldASeat_under500ConcurrentRequests` | 500 virtual threads, released together by a `CountDownLatch`, fight for one seat → **exactly 1 winner**, the DB row and the Redis key both name the winner |
| `…overlappingMultiSeatRequestsNeverPartiallySucceed` | 300 requests for overlapping groups of 2–4 seats: every winner holds *all* its seats, every loser *none*, nothing double-counted |
| `…databaseLayerAloneAllowsExactlyOneHolder_under200ConcurrentTransactions` | Redis **bypassed**: 200 concurrent transactions run the UPDATE directly → exactly 1 row updated. The safety net works on its own |
| `…databaseRefusesDoubleHoldEvenIfRedisLostTheHold` | Redis "forgets" a hold → second booking still refused by Postgres, and its Redis key cleaned up |
| `…onlyTheOwnerCanReleaseAHold`, `…expiredHoldCanBeTakenOver…`, `…seatThatDoesNotExist…` | release ownership, expiry, all-or-nothing with an unknown seat |
| `SeatHoldServiceTest` (unit, Mockito) | the decision logic for every Redis/DB answer combination, including "DB throws → Redis hold still undone" |
| `ShowCreatedToSeatMapIT` | real Kafka → rows → seat map; duplicate message harmless; a malformed message doesn't block the one behind it; 404 and 400 cases |
| `CatalogApiIT` | full venue→event→show flow, reads the **real** `show.created` back from Kafka (28 seats, right prices); role and ownership rules; 400/422/404 cases; city filter |
| `VenueTest` | seat grid generation (x/y, sections stacked) |
| `GlobalExceptionHandlerMvcTest` | the error-handler fix |

Each concurrency test creates its own random show, so tests never share data and need no cleanup. `future.get()` on every task re-throws any exception from inside a thread; without it, a crashing thread would just count as a "loser" and hide a bug.

---

## 2. Run it (Windows)

### 2.1 Build and test

Docker Desktop must be running (the `*IT` tests start containers).

```powershell
.\scripts\dev.ps1 test        # = .\mvnw.cmd clean verify
```

Expected: `BUILD SUCCESS`, 58 tests: common-lib 12, api-gateway 15, event-catalog-service 3 + 9 IT, inventory-service 7 + 12 IT. The first run downloads the test images; after that the whole build takes about 1.5 minutes.

Expected log noise: `Giving up on message … Unrecognized token 'this'` is the poison-pill test feeding inventory a non-JSON message *on purpose*.

### 2.2 Run everything and seed demo data

```powershell
.\scripts\dev.ps1 app-up      # builds jars + images, starts infra + gateway + catalog + inventory
.\scripts\dev.ps1 status      # wait until all show "healthy" (about 1 minute)
.\scripts\dev.ps1 seed
```

`seed` does through the gateway, with real Keycloak tokens, what an admin and an organizer would do:

```
1/4  admin1 creates a venue (500 seats)...
     venue 3449…: 500 seats
2/4  organizer1 creates an event...
3/4  organizer1 creates a show (sale open now, starts tomorrow)...
4/4  waiting for inventory to open the seats (show.created via Kafka)...
     seat map ready: 500 available, 0 held, 0 booked
Show id: 5ea4…
```

Running it again creates another venue, event and show; that's harmless.

### 2.3 Look around

- **Seat map:** `Invoke-RestMethod http://localhost:8080/api/shows/<showId>/seats | Select-Object available, held, booked`
- **Events in a city:** `Invoke-RestMethod "http://localhost:8080/api/events?city=mumbai"`
- **Swagger UI:** http://localhost:8081/swagger-ui.html (catalog) and http://localhost:8083/swagger-ui.html (inventory)
- **Kafka UI:** http://localhost:8089 → Topics → `show.created` → Messages: the full JSON envelope with 500 seats
- **The data:**
  ```powershell
  docker exec -it flashseat-postgres-1 psql -U flashseat -d inventory_db -c "select section_name, status, count(*) from show_seat group by 1,2"
  ```
- **Logs**, showing the event crossing between services in about 100 ms:
  ```powershell
  .\scripts\dev.ps1 logs event-catalog-service   # Published show.created for show … (500 seats)
  .\scripts\dev.ps1 logs inventory-service       # Show …: 500 of 500 seats created
  ```
- **Role checks** (PowerShell 7, `pwsh`):
  ```powershell
  $t = (Invoke-RestMethod -Method Post http://localhost:8180/realms/flashseat/protocol/openid-connect/token `
        -Body @{grant_type='password'; client_id='flashseat-dev'; username='user1'; password='password'}).access_token
  Invoke-WebRequest -Method Post http://localhost:8080/api/venues -Headers @{Authorization="Bearer $t"} `
        -ContentType application/json -Body '{}' -SkipHttpErrorCheck | Select-Object StatusCode   # 403
  ```

### 2.4 Run a service from the IDE instead

Start the infrastructure only (`.\scripts\dev.ps1 infra-up`), then run `CatalogApplication` or `InventoryApplication` from IntelliJ. The defaults in `application.yml` point at `localhost`. If the same service is also running in Docker, stop that container first (`docker stop flashseat-inventory-service-1`), otherwise the port is taken.

### 2.5 Troubleshooting

| Symptom | Likely cause | Fix |
|---|---|---|
| `*IT` tests fail with "Could not find a valid Docker environment" | Docker Desktop isn't running | Start it, wait for "Engine running", re-run |
| `seed` step 4 times out | inventory isn't consuming | `.\scripts\dev.ps1 logs inventory-service`; check Kafka is healthy |
| Seat map 404 right after creating a show | `show.created` not processed yet (normally <1 s) | Retry; if it stays 404, see the "dual write" gap in §1.3 and check catalog's logs for `FAILED to publish` |
| Service won't start: `Schema-validation: missing column` | Entity and migration disagree | Fix the entity, or add a new `V2__` migration. Never edit `V1` |
| Service won't start: `Migration checksum mismatch` | A migration that already ran was edited | Revert the edit; locally you can also `.\scripts\dev.ps1 reset` (deletes data) |
| `400 Failed to read request` with no details | Malformed JSON, or a wrong type (e.g. text for a number) | Compare your body with Swagger UI's example |
| `Address already in use: 8081/8083` | Service running in Docker AND in the IDE | Stop one of them |

---

## 3. Check your understanding (interview questions)

1. Walk through what happens when 500 users click the same seat at the same moment. Which layer stops whom, and why are there two layers?
2. Why must the hold be a **Lua script** and not `EXISTS` then `SET` from Java? What would go wrong?
3. The `UPDATE … WHERE status = 'AVAILABLE'` has no explicit lock (`SELECT … FOR UPDATE`). Why is it still safe under concurrency? *(Row locks taken by UPDATE, re-evaluation of WHERE under READ COMMITTED.)*
4. What is the `{showId}` in the Redis key for? What breaks on Redis Cluster without it?
5. Why does release check the owner (`GET == bookingId`) before deleting? Describe the bug it prevents.
6. The catalog publishes `show.created` AFTER_COMMIT. What can still go wrong, and how does a transactional outbox fix it? Why not publish inside the transaction?
7. Kafka is at-least-once. How is the `show.created` consumer made safe against duplicates *without* an inbox table?
8. Why does `show.created` carry all seats and prices, instead of inventory calling catalog's API? What are the limits of that choice?
9. What is the N+1 query problem? Point to two places in the catalog code that avoid it.
10. Why did a missing `"highDemand"` field produce a 400 in Jackson 3, and why are request fields `Boolean`/`Long` instead of `boolean`/`long`?

---

## 4. What's next: Stage 3

**The booking saga:**
- **booking-service** (port 8084), the saga orchestrator. `POST /api/bookings` (`202 Accepted`) → `booking.created` → inventory holds seats (using this stage's `SeatHoldService`) → `seats.held` / `seats.hold-failed` → …
- **Transactional outbox** in common-lib (polling relay with `FOR UPDATE SKIP LOCKED`), which also closes this stage's `show.created` gap.
- **Inbox table** (`processed_event`) for idempotent consumers.
- **Hold expiry sweeper** with **ShedLock**, so only one instance runs it.
- Compensation: release seats when a booking fails or expires.
