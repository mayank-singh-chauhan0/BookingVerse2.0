# FlashSeat code guide: start here

This guide explains every file in the project, so that you can answer any question about it. The eight [stage documents](../stages/) tell the story of how it was built. This guide explains how it works **today**.

## How to study it

Don't read it in one go. One chapter a day is enough. For each chapter:

1. Read the chapter.
2. Open the files it names and read the code and its comments.
3. Answer the "Can you explain it?" questions **out loud**, without looking.

| Day | Chapter | What you learn |
|---|---|---|
| 1 | This page | The big picture and the story of one booking |
| 2 | [1. Common library](01-common-lib.md) | Outbox, inbox, retries, errors: every service uses them |
| 3 | [2. API gateway](02-api-gateway.md) | Login check, rate limit, queue check |
| 4 | [3. Event catalog](03-event-catalog.md) | A normal Spring Boot service with JPA |
| 5 | [4. Waiting room](04-waiting-room.md) | The queue in Redis |
| 6 | [5. Inventory](05-inventory.md) | **Why no seat is sold twice** |
| 7 | [6. Booking](06-booking.md) | **The saga and idempotency keys** |
| 8 | [7. Payment and mock bank](07-payment-and-bank.md) | **Why nobody is charged twice** |
| 9 | [8. Frontend](08-frontend.md) | The Angular app |
| 10 | [9. Infrastructure, scripts, tests](09-infra-scripts-tests.md) | Docker, monitoring, what each test proves |
| 11 | [10. Interview questions](10-interview-questions.md) | Practice, and honest answers about what is missing |

Short of time? Read this page, then chapters 5, 6, 7 and 10.

---

## The project in one minute (learn this by heart)

> "FlashSeat is a ticket booking platform for flash sales, when thousands of people want the same seats in the same second. It guarantees two things: no seat is sold twice, and nobody is charged twice. It's built from Spring Boot microservices that talk through Kafka. A waiting room in Redis lets people in at a fixed speed. Seats are held with an atomic Lua script in Redis, and Postgres checks again. A saga in the booking service coordinates seats and payment, and undoes the earlier steps if something fails. I load-tested it with 2,000 users in 10 seconds on my laptop: 500 seats sold, no errors, and an audit across all databases found no double sale."

---

## The parts

| Part | Port | Job | Stores data in |
|---|---|---|---|
| frontend | 4200 | The website (Angular) | nothing |
| api-gateway | 8080 | The only door: checks login, limits requests, checks the queue token | Redis |
| event-catalog-service | 8081 | Venues, events, shows, prices | Postgres `catalog_db` |
| waiting-room-service | 8082 | The queue for popular shows | Redis only |
| inventory-service | 8083 | Which seat is free, held or sold | Postgres `inventory_db` + Redis |
| booking-service | 8084 | The booking and its state. **Directs the saga** | Postgres `booking_db` |
| payment-service | 8085 | Charges, refunds, the ledger | Postgres `payment_db` |
| mock-bank | 8090 | Plays the outside bank | memory |
| common-lib | - | Shared code, a jar, not a service | - |
| Keycloak | 8180 | Login and tokens | Postgres `keycloak_db` |

**Two ways to talk:**

- **HTTP** when somebody waits for an answer: browser → gateway → service, and payment → bank.
- **Kafka** between our own services. Booking never calls inventory directly. If inventory is down, the message waits in Kafka and nothing is lost.

**Each service owns its database.** No service reads another service's tables. If it needs foreign data, it gets a copy through an event. Example: inventory copies the seats and prices from `show.created`.

---

## The story of one booking

If you can tell this story, you can explain the whole project. Follow it in the code at least once.

**Before: getting in**

1. The user opens a popular show and joins the queue. [WaitingRoomService](../../waiting-room-service/src/main/java/dev/flashseat/waitingroom/queue/WaitingRoomService.java) adds the user to a sorted list in Redis.
2. Once a second, [AdmissionTicker](../../waiting-room-service/src/main/java/dev/flashseat/waitingroom/queue/AdmissionTicker.java) lets the next people in. The browser learns its position through a live stream ([QueueStreams](../../waiting-room-service/src/main/java/dev/flashseat/waitingroom/api/QueueStreams.java)).
3. It's the user's turn. They get an **admission token**: "user X may book show Y for 10 minutes".

**Step 1: booking**

4. The user picks seats. The browser sends `POST /api/bookings` with the login token, the admission token and an `Idempotency-Key`.
5. The gateway checks all of it and passes it on ([SecurityConfig](../../api-gateway/src/main/java/dev/flashseat/gateway/config/SecurityConfig.java), [WaitingRoomGatewayFilterFactory](../../api-gateway/src/main/java/dev/flashseat/gateway/filter/WaitingRoomGatewayFilterFactory.java)).
6. [BookingService](../../booking-service/src/main/java/dev/flashseat/booking/service/BookingService.java) saves the booking as `PENDING` and writes the message `booking.created` into its **outbox table**, in the same transaction. It answers **202 Accepted**: "noted, the result comes later".

**Step 2: holding the seats**

7. [OutboxRelay](../../common-lib/src/main/java/dev/flashseat/common/outbox/OutboxRelay.java) sends the message to Kafka.
8. Inventory receives it ([BookingEventsListener](../../inventory-service/src/main/java/dev/flashseat/inventory/messaging/BookingEventsListener.java)). [SeatHoldService](../../inventory-service/src/main/java/dev/flashseat/inventory/seat/service/SeatHoldService.java) tries to hold the seats, first in Redis, then in Postgres. All of them or none.
9. It answers `seats.held`, with the prices and the time until which the seats are held (7 minutes).
10. [BookingSaga](../../booking-service/src/main/java/dev/flashseat/booking/saga/BookingSaga.java) sets the booking to `SEATS_HELD`. The browser, which asks every 1.5 seconds, shows the timer and the pay button.

**Step 3: paying**

11. `POST /api/bookings/{id}/pay`: the booking becomes `PAYMENT_PENDING`, and `payment.requested` goes out.
12. [PaymentService](../../payment-service/src/main/java/dev/flashseat/payment/service/PaymentService.java) first saves the payment, then calls the bank, then saves the result and writes two ledger lines. It answers `payment.succeeded`.

**Step 4: confirming**

13. The saga sets `CONFIRMING` and asks inventory to finish (`booking.confirm`).
14. Inventory changes the seats from `HELD` to `BOOKED` and answers `seats.booked`. Everybody who looks at the seat map sees it live.
15. The saga sets `CONFIRMED`. Done.

**And if something fails?**

| What happens | What the saga does |
|---|---|
| A seat is already taken | Booking `FAILED` |
| The card is declined | Booking `CANCELLED`, seats released |
| The user never pays | After 7 minutes: `EXPIRED`, seats released |
| The bank doesn't answer | Nothing is guessed. The payment stays `PENDING`, and a job asks the bank what happened |
| The money arrives after the time is up | Booking `EXPIRED`, money refunded |
| The user cancels a confirmed booking | `REFUND_PENDING` → `REFUNDED`, seats on sale again |

---

## How every service is built inside

Learn this pattern once and you know your way around everywhere:

```
HTTP request  → Controller ─┐
                            ├→ Service (rules, transaction) → Repository → Postgres
Kafka message → Listener ───┘                               → OutboxWriter → Kafka
```

| Folder | Contains |
|---|---|
| `api` | Controllers: turn HTTP into a method call. No business rules |
| `api/dto` | The JSON that goes in and out. Never the database classes themselves |
| `messaging` | Kafka listeners: turn a message into a method call |
| `service` | The business rules and transactions |
| `domain` | The database classes (entities) and status enums |
| `repository` | Database queries |
| `config` | Security, topics, settings |
| `resources/application.yml` | Port, database, Kafka, timeouts |
| `resources/db/migration` | The SQL files that create the tables (Flyway) |

---

## Five ideas that appear everywhere

| Idea | In one sentence | Where |
|---|---|---|
| **Outbox** | A message is first saved as a database row together with the change, and sent to Kafka afterwards, so it can't get lost | Chapter 1 |
| **Inbox** | We remember which messages we have processed, so a message that arrives twice has an effect once | Chapter 1 |
| **Saga** | A process over several services, in steps, where each step can be undone | Chapter 6 |
| **Idempotent** | Doing it twice has the same effect as doing it once | Chapters 5, 6, 7 |
| **Ask for the state first** | Every change checks the current state: "hold this seat *if it is free*" | Chapters 5, 6 |

## Can you explain it?

1. Tell the story of one booking, from click to `CONFIRMED`, in two minutes.
2. Why does `POST /api/bookings` answer 202 and not 201?
3. Why do the services use Kafka, and not HTTP, between each other?
4. What happens if inventory is down for a minute during a sale?

<details><summary>Short answers</summary>

2. 201 means "created and finished". Here only the wish is recorded. Whether the seats are free is decided later by another service.
3. With HTTP, booking would fail whenever inventory or payment is down or slow. With Kafka the message waits. It also smooths out the rush.
4. Bookings stay `PENDING`. When inventory is back, it works through the waiting messages. Bookings without an answer after 2 minutes become `EXPIRED`.

</details>
