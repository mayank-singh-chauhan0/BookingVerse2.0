# 5. Inventory (`inventory-service`)

Knows for each seat of each show: is it **AVAILABLE**, **HELD** or **BOOKED**? This is where the guarantee "no seat is sold twice" is kept. Expect most interview questions here.

```
AVAILABLE ──hold──► HELD ──payment done──► BOOKED

Back to AVAILABLE:
  from HELD    when 7 minutes are over, the card is declined, or the user cancels
  from BOOKED  only when a confirmed booking is cancelled and refunded
```

## Why no seat is sold twice

**The danger.** Two users click seat A1 at the same moment. A naive program does this:

```
User 1: is A1 free? → yes
User 2: is A1 free? → yes        ← both saw "free"
User 1: take A1
User 2: take A1                  ← sold twice
```

Between *checking* and *taking* there is a gap (a race condition). Both layers below close the gap by checking and taking **in one step**.

### Layer 1: Redis, for speed ([hold_seats.lua](../../inventory-service/src/main/resources/scripts/hold_seats.lua))

```
for each seat:  is there a key from another booking?  → return 0, change nothing
for each seat:  SET key = booking id, expires after 420 s
return 1
```

Redis runs a script as one step. Nobody gets in between. Of 500 people who want the same seat, 499 are sent away here, without touching the database.

Why two loops? Because it's all or nothing: if the third seat is taken, the first two must not stay held.

### Layer 2: Postgres, for safety ([ShowSeatRepository](../../inventory-service/src/main/java/dev/flashseat/inventory/seat/repository/ShowSeatRepository.java))

```sql
UPDATE show_seat SET status = 'HELD', booking_id = ...
 WHERE seat_id IN (...) AND (status = 'AVAILABLE' OR <expired hold> OR <already mine>)
```

The condition is part of the `UPDATE`. Postgres locks the row while it changes it. A second transaction has to wait, then checks the condition again and finds the seat taken. If fewer rows were changed than seats requested, we undo it.

**Why both?** Redis is fast but can lose data in a crash. Postgres is safe but slower. Redis carries the load, Postgres has the last word. A test proves that Postgres alone is also enough: `databaseLayerAloneAllowsExactlyOneHolder`.

## The files

### Holding, booking, releasing

| File | What it does | Why it is like this |
|---|---|---|
| [SeatHoldService](../../inventory-service/src/main/java/dev/flashseat/inventory/seat/service/SeatHoldService.java) | `hold()`: Redis, then Postgres. `release()`: the other way round | If Postgres says no, the Redis keys are removed in `finally`. Otherwise the seats would look taken for 7 minutes |
| [SeatBookingService](../../inventory-service/src/main/java/dev/flashseat/inventory/seat/service/SeatBookingService.java) | `confirm()`: HELD → BOOKED. `unbook()`: after a refund | Success means "all seats belong to this booking now", so a repeated message is fine |
| [SeatLockScripts](../../inventory-service/src/main/java/dev/flashseat/inventory/redis/SeatLockScripts.java) | Calls the Lua scripts | The `{showId}` in the key keeps all seats of a show on one server in a Redis cluster. Lua needs that |
| [hold_seats.lua](../../inventory-service/src/main/resources/scripts/hold_seats.lua) | Holds all seats or none | See above |
| [release_seats.lua](../../inventory-service/src/main/resources/scripts/release_seats.lua) | Releases seats, but **only your own** | A late message must not free a seat that somebody else holds by now |
| [mark_booked.lua](../../inventory-service/src/main/resources/scripts/mark_booked.lua) | Removes the expiry time of sold seats | Redis keeps sending people away for sold seats |
| [ShowSeat](../../inventory-service/src/main/java/dev/flashseat/inventory/seat/domain/ShowSeat.java) | One seat of one show. `effectiveStatus()`: an expired hold counts as free | `@Version` protects against two changes at once |
| [ShowSeatId](../../inventory-service/src/main/java/dev/flashseat/inventory/seat/domain/ShowSeatId.java) | The key: show + seat | The same chair exists once for each show |
| [SeatStatus](../../inventory-service/src/main/java/dev/flashseat/inventory/seat/domain/SeatStatus.java) | AVAILABLE, HELD, BOOKED | - |
| [ShowSeatRepository](../../inventory-service/src/main/java/dev/flashseat/inventory/seat/repository/ShowSeatRepository.java) | The SQL for each change, always with a condition | One clear SQL statement instead of something Hibernate generates |
| [HoldExpirySweeper](../../inventory-service/src/main/java/dev/flashseat/inventory/seat/service/HoldExpirySweeper.java) | Every 30 s: expired holds become free | Not needed for correctness, because expired holds already count as free. It tidies up and tells the browsers |

### Messages from Kafka

| File | What it does |
|---|---|
| [ShowEventsListener](../../inventory-service/src/main/java/dev/flashseat/inventory/messaging/ShowEventsListener.java) | `show.created` → create the seats |
| [ShowSeatInitializer](../../inventory-service/src/main/java/dev/flashseat/inventory/seat/service/ShowSeatInitializer.java) | Writes all rows as a batch. `ON CONFLICT DO NOTHING`: a repeated message changes nothing |
| [BookingEventsListener](../../inventory-service/src/main/java/dev/flashseat/inventory/messaging/BookingEventsListener.java) | Receives `booking.created`, `booking.confirm`, `seats.release`, each through the inbox |
| [BookingCommandHandler](../../inventory-service/src/main/java/dev/flashseat/inventory/messaging/BookingCommandHandler.java) | Does the work and writes the answer into the outbox. "Seat taken" is a normal **answer**, not an exception. Exceptions are for technical errors, where a retry helps |
| [SaleWindowRepository](../../inventory-service/src/main/java/dev/flashseat/inventory/seat/repository/SaleWindowRepository.java) | When does the sale start and end? No hold outside it |

### Seat map

| File | What it does | Why it is like this |
|---|---|---|
| [SeatMapController](../../inventory-service/src/main/java/dev/flashseat/inventory/seat/api/SeatMapController.java) | `GET /api/shows/{id}/seats` and the live stream `/seats/stream` | Public, without login |
| [SeatMapService](../../inventory-service/src/main/java/dev/flashseat/inventory/seat/service/SeatMapService.java) | Reads all seats from the database | - |
| [SeatMapCache](../../inventory-service/src/main/java/dev/flashseat/inventory/seat/service/SeatMapCache.java) | Keeps the map in memory for at most 1 second | With 1,000 visitors, one loads and the others wait for the same result. Holding a seat **never** uses the cache |
| [SeatStreams](../../inventory-service/src/main/java/dev/flashseat/inventory/seat/stream/SeatStreams.java) | The open browser connections of this instance | Sends a sign of life every 20 s, so proxies don't close them |
| [SeatChangeRelay](../../inventory-service/src/main/java/dev/flashseat/inventory/seat/stream/SeatChangeRelay.java) | Tells all instances about a change, through Redis pub/sub | The browser may be connected to instance A while the seat was sold on B. Sent only **after** the commit |
| [SeatsChanged](../../inventory-service/src/main/java/dev/flashseat/inventory/seat/stream/SeatsChanged.java) | The message: these seats have this status now | No status means "reload the map" |
| [SeatMapResponse](../../inventory-service/src/main/java/dev/flashseat/inventory/seat/api/dto/SeatMapResponse.java) | The JSON | Without the booking id: nobody needs to know who holds a seat |

### The rest

| File | What it does |
|---|---|
| [InventoryApplication](../../inventory-service/src/main/java/dev/flashseat/inventory/InventoryApplication.java) | Start class |
| [InventoryProperties](../../inventory-service/src/main/java/dev/flashseat/inventory/config/InventoryProperties.java) | Hold time (420 s), at most 6 seats |
| [KafkaConfig](../../inventory-service/src/main/java/dev/flashseat/inventory/config/KafkaConfig.java), [RedisConfig](../../inventory-service/src/main/java/dev/flashseat/inventory/config/RedisConfig.java), [SecurityConfig](../../inventory-service/src/main/java/dev/flashseat/inventory/config/SecurityConfig.java) | Topics; listening to Redis; who may do what |
| [application.yml](../../inventory-service/src/main/resources/application.yml) | Settings, e.g. 20 database connections, 6 Kafka threads per topic |
| [V1__create_show_seat.sql](../../inventory-service/src/main/resources/db/migration/V1__create_show_seat.sql) | The seat table. `CHECK`: a HELD seat must have an owner and an end time. One index covers only HELD seats, so it stays small |
| [V2__create_outbox_inbox.sql](../../inventory-service/src/main/resources/db/migration/V2__create_outbox_inbox.sql), [V3__create_shedlock.sql](../../inventory-service/src/main/resources/db/migration/V3__create_shedlock.sql), [V5__outbox_trace_parent.sql](../../inventory-service/src/main/resources/db/migration/V5__outbox_trace_parent.sql) | Outbox, inbox, ShedLock, trace column |
| [V4__create_show_sale_window.sql](../../inventory-service/src/main/resources/db/migration/V4__create_show_sale_window.sql) | The sale times |
| [Dockerfile](../../inventory-service/Dockerfile), [pom.xml](../../inventory-service/pom.xml) | Image and dependencies |

## Can you explain it?

1. 500 people want the same seat in the same millisecond. What happens, step by step?
2. Why a Lua script and not `GET`, then `SET`?
3. Redis crashes and forgets all holds. Is a seat sold twice?
4. What is the difference between optimistic and pessimistic locking? What do you use?
5. A hold expires while the customer is paying. What happens?
6. Why don't you use a distributed lock like Redlock?

<details><summary>Short answers</summary>

1. Redis runs the scripts one after another. The first sets the key. The other 499 see it and get "taken". Only the winner reaches Postgres.
2. Between two commands, another client can get in. A script runs as one step.
3. No. The `UPDATE` in Postgres only works if the seat is free there. There it is still HELD, so the second hold fails.
4. Pessimistic: lock the row, then work on it. Optimistic: work, and check when saving whether somebody changed it. For seats we use a conditional `UPDATE`, where the check and the change are one statement. Bookings use `@Version`, which is optimistic.
5. A payment can only *start* while at least 30 s are left. If the money still arrives too late, the booking expires and the money is refunded.
6. A lock protects the gap between checking and taking. We have no gap, because both are one step. And a lock can expire while its owner is still working.

</details>
