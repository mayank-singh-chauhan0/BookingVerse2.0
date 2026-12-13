# 6. Booking (`booking-service`)

Manages bookings and **directs the saga**. It never touches a seat or money itself. It tells inventory and payment what to do and reacts to their answers.

## What is a saga?

Seats are in one database, payments in another. There is no shared transaction. So we split the process into steps, and each step can be **undone** (a *compensation*).

| Step | Done by | Undo |
|---|---|---|
| 1. Hold the seats | inventory | Release the seats |
| 2. Charge the card | payment | Refund |
| 3. Mark the seats as sold | inventory | Release the sold seats |

**Orchestration or choreography?** In our saga, one service (booking) knows the whole process and gives the orders. That's *orchestration*. With *choreography*, each service would react to the others, and nobody would know the whole picture. We chose orchestration because you can read the process in one class, [BookingSaga](../../booking-service/src/main/java/dev/flashseat/booking/saga/BookingSaga.java), and one table shows where each booking stands.

## The states ([BookingStatus](../../booking-service/src/main/java/dev/flashseat/booking/domain/BookingStatus.java))

The normal way:

```
PENDING → SEATS_HELD → PAYMENT_PENDING → CONFIRMING → CONFIRMED
```

The ways out:

| From | To | Why |
|---|---|---|
| PENDING | FAILED | The seats are taken |
| PENDING, SEATS_HELD | CANCELLED | The user cancels |
| PAYMENT_PENDING | CANCELLED | The card is declined |
| PENDING, SEATS_HELD, PAYMENT_PENDING | EXPIRED | The time is up |
| CONFIRMING | FAILED | Paid, but the seats are gone → refund |
| CONFIRMED | REFUND_PENDING → REFUNDED | The user cancels after paying |

A table in this class says which change is allowed. Anything else throws an error. So a cancelled booking can never become confirmed.

**Why does `CONFIRMING` exist?** The money is taken, but the seats aren't marked as sold yet. The customer has paid, so the timeout must not end this booking.

## Two rules of the saga

1. **Always check the current state first.** Answers can arrive late or in a strange order. Example: the user cancels, and *then* `seats.held` arrives. The saga sees `CANCELLED` and releases the seats again.
2. **Money we can't use goes back.** Whenever a payment succeeds but the booking can't be completed, a refund is ordered.

## The idempotency key

**The danger:** the user clicks "Book", the network breaks, the browser tries again. Two bookings?

**The solution** ([IdempotentRequests](../../booking-service/src/main/java/dev/flashseat/booking/idempotency/IdempotentRequests.java)): the browser creates one key per action and sends the same key with each retry. In one transaction:

1. `INSERT` the key, `ON CONFLICT DO NOTHING`.
2. Row inserted → first time. Do the work and save the answer with the key.
3. Not inserted → seen before. Return the saved answer.

**Two retries at the same moment?** The second `INSERT` hits the same primary key, and Postgres makes it **wait** until the first transaction is finished. Then it gets the saved answer. This was tested: 50 customers sent the same request 10 times at once. Result: exactly 50 bookings and 50 payments.

**The same key with different content?** Error 422. We notice it through a hash of the request.

## The files

### API

| File | What it does |
|---|---|
| [BookingController](../../booking-service/src/main/java/dev/flashseat/booking/api/BookingController.java) | Create, read, pay, cancel, my bookings. Create and pay answer 202, because the result comes later |
| [CreateBookingRequest](../../booking-service/src/main/java/dev/flashseat/booking/api/dto/CreateBookingRequest.java) | Show and seats. **No price**: otherwise somebody could book for ₹1 |
| [PayRequest](../../booking-service/src/main/java/dev/flashseat/booking/api/dto/PayRequest.java) | The test card |
| [BookingResponse](../../booking-service/src/main/java/dev/flashseat/booking/api/dto/BookingResponse.java), [BookingPage](../../booking-service/src/main/java/dev/flashseat/booking/api/dto/BookingPage.java) | The JSON in the answers |
| [BookingService](../../booking-service/src/main/java/dev/flashseat/booking/service/BookingService.java) | What the customer can do: `create`, `pay`, `cancel`. Each saves the change and the message in one transaction. Somebody else's booking gives 404, not 403, so nobody learns that it exists |

### Saga

| File | What it does |
|---|---|
| [SagaEventsListener](../../booking-service/src/main/java/dev/flashseat/booking/saga/SagaEventsListener.java) | Receives the seven kinds of answer, through the inbox |
| [BookingSaga](../../booking-service/src/main/java/dev/flashseat/booking/saga/BookingSaga.java) | **The heart.** One method per answer: what is the next step? |
| [SagaMessages](../../booking-service/src/main/java/dev/flashseat/booking/saga/SagaMessages.java) | Every message that booking sends, in one place |
| [BookingTimeoutSweeper](../../booking-service/src/main/java/dev/flashseat/booking/saga/BookingTimeoutSweeper.java) | Every 10 s: ends bookings that weren't paid in time, or never got an answer (2 minutes) |

### Domain

| File | What it does |
|---|---|
| [Booking](../../booking-service/src/main/java/dev/flashseat/booking/domain/Booking.java) | The booking. No setters, only methods such as `cancel()` and `confirmed()`. Each change goes through `moveTo()`, which checks the state and writes the history |
| [BookingStatus](../../booking-service/src/main/java/dev/flashseat/booking/domain/BookingStatus.java) | The states and the allowed changes |
| [BookingItem](../../booking-service/src/main/java/dev/flashseat/booking/domain/BookingItem.java) | One seat and its price |
| [BookingHistoryEntry](../../booking-service/src/main/java/dev/flashseat/booking/domain/BookingHistoryEntry.java) | One line of history: from, to, why, when |
| [BookingRepository](../../booking-service/src/main/java/dev/flashseat/booking/repository/BookingRepository.java) | Queries: my bookings, expired bookings |

### The rest

| File | What it does |
|---|---|
| [IdempotentRequests](../../booking-service/src/main/java/dev/flashseat/booking/idempotency/IdempotentRequests.java) | See above |
| [IdempotencyKeyCleanup](../../booking-service/src/main/java/dev/flashseat/booking/idempotency/IdempotencyKeyCleanup.java) | Deletes keys after 24 hours |
| [BookingMetrics](../../booking-service/src/main/java/dev/flashseat/booking/metrics/BookingMetrics.java) | Counts bookings per state and measures how long the saga takes. Counts only **after** the commit, or a rolled-back change would be counted too |
| [BookingApplication](../../booking-service/src/main/java/dev/flashseat/booking/BookingApplication.java) | Start class |
| [BookingProperties](../../booking-service/src/main/java/dev/flashseat/booking/config/BookingProperties.java) | At most 6 seats, 2 minutes without an answer, no new payment in the last 30 s of a hold |
| [KafkaConfig](../../booking-service/src/main/java/dev/flashseat/booking/config/KafkaConfig.java), [SecurityConfig](../../booking-service/src/main/java/dev/flashseat/booking/config/SecurityConfig.java) | Topics; everything needs a login |
| [application.yml](../../booking-service/src/main/resources/application.yml) | Settings |
| [V1__create_booking.sql](../../booking-service/src/main/resources/db/migration/V1__create_booking.sql) | Bookings, seats, history |
| [V2__create_outbox_inbox.sql](../../booking-service/src/main/resources/db/migration/V2__create_outbox_inbox.sql), [V3__create_shedlock.sql](../../booking-service/src/main/resources/db/migration/V3__create_shedlock.sql), [V5__outbox_trace_parent.sql](../../booking-service/src/main/resources/db/migration/V5__outbox_trace_parent.sql) | Outbox, inbox, ShedLock, trace column |
| [V4__refunds_and_idempotency.sql](../../booking-service/src/main/resources/db/migration/V4__refunds_and_idempotency.sql) | The refund states and the table for the keys |
| [Dockerfile](../../booking-service/Dockerfile), [pom.xml](../../booking-service/pom.xml) | Image and dependencies |

## Can you explain it?

1. What is a saga, and why not a distributed transaction (2PC)?
2. The payment succeeds, but the seats are gone. What happens?
3. The customer cancels at the same moment as `seats.held` arrives. What happens?
4. How does the idempotency key work when two requests arrive at the same time?
5. What is the difference between the idempotency key and the inbox?
6. What happens when booking-service crashes in the middle of a saga?

<details><summary>Short answers</summary>

1. Local transactions plus undo steps. With 2PC, all participants must be up, and they hold locks while they wait for each other. One slow service would block everybody.
2. Inventory answers `seats.book-failed`. The saga sets FAILED and orders a refund.
3. Both change the same row. `@Version` lets only one win. The other fails: a Kafka message is retried and then sees the new state, a click gets 409.
4. The second `INSERT` waits for the first transaction, then returns the saved answer.
5. The key protects against repeated **HTTP requests** from the client. The inbox protects against repeated **Kafka messages**.
6. Nothing is lost. The state is in the database, unsent messages are in the outbox, unread answers are in Kafka. After the restart it continues.

</details>
