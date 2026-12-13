# Stage 4: Payments, resilience and idempotency

**Goal:** real money handling, at least against a realistic fake bank. The promise from the README, "no customer is ever charged twice", now has to hold when the bank is slow, down, or loses its answer, and when the customer double-clicks "Pay".

- **mock-bank** (port 8090, new) is a fake payment provider with test cards: always approve, always decline, 5 s delay, and "charged but the answer is lost". It honours an `Idempotency-Key`, like Stripe does.
- **payment-service** (port 8085, new) consumes `payment.requested` and `payment.refund-requested` and calls the bank through **Resilience4j** (retry with exponential backoff, circuit breaker, timeouts). It replies with `payment.succeeded` / `payment.failed` / `payment.refunded` and keeps a **double-entry ledger**.
  - A timeout is treated as "outcome unknown", never as "failed". A **reconciler** later asks the bank what happened before it tries again.
- **Idempotency-Key** on `POST /api/bookings` and `POST /api/bookings/{id}/pay`, implemented with a single Postgres transaction.
- **Cancel a CONFIRMED booking:** `REFUND_PENDING` → seats back on sale + refund → `REFUNDED`.
- **Retry topics and dead-letter topics** replace "retry 3 times, then log and skip": a failed message goes to `<topic>-retry`, then to `<topic>-dlt`.
- `dev.ps1 fake-payment` is gone. `book` now really pays.

---

## 1. What we built and why

```
BookingPlatform/
├── pom.xml                                       ← + payment-service, mock-bank modules; WireMock version
├── common-lib/src/main/java/dev/flashseat/common/
│   ├── event/Topics.java                         ← + payment.refunded
│   ├── event/SagaEvents.java                     ← PaymentRequested + cardToken; PaymentRefunded (NEW);
│   │                                               SeatsRelease + includeBooked
│   └── messaging/MessagingConfiguration.java     ← retry topics + DLT replace the DefaultErrorHandler
├── mock-bank/                                    (NEW MODULE, no common-lib: it's "someone else's" system)
│   ├── Dockerfile
│   └── src/main/java/dev/flashseat/mockbank/
│       ├── MockBankApplication.java, MockBankProperties.java
│       ├── TestCard.java                         ← which card number does what
│       ├── Bank.java                             ← in-memory charges/refunds, idempotent by key
│       └── BankController.java                   ← POST /v1/charges, GET /v1/charges/by-key/{key}, POST /v1/refunds
├── payment-service/                              (NEW MODULE)
│   ├── Dockerfile
│   └── src/main/java/dev/flashseat/payment/
│       ├── config/       PaymentProperties, SecurityConfig, KafkaConfig
│       ├── bank/         BankClient, ResilientBank, BankRejectedException, BankUnavailableException
│       ├── domain/       Payment, PaymentStatus, Refund, LedgerEntry
│       ├── repository/   PaymentRepository, RefundRepository, LedgerEntryRepository
│       ├── service/      PaymentService, PaymentReconciler, BankOutcome
│       ├── messaging/    PaymentEventsListener
│       └── api/          PaymentController         ← GET /api/payments/by-booking/{bookingId}
│       resources/db/migration/ V1 payment+refund+ledger, V2 outbox+inbox, V3 shedlock
├── booking-service/
│   ├── domain/BookingStatus.java, Booking.java  ← + REFUND_PENDING, REFUNDED
│   ├── idempotency/IdempotentRequests.java       ← the Idempotency-Key logic (NEW)
│   ├── idempotency/IdempotencyKeyCleanup.java    ← forget keys after 24 h (NEW)
│   ├── api/BookingController.java, dto/PayRequest.java (NEW)
│   ├── service/BookingService.java               ← pay(cardToken); cancel of a CONFIRMED booking
│   ├── saga/BookingSaga.java, SagaEventsListener.java, SagaMessages.java  ← payment.refunded
│   └── db/migration/V4__refunds_and_idempotency.sql (NEW)
├── inventory-service/
│   ├── seat/service/SeatBookingService.java      ← + unbook()
│   └── messaging/BookingCommandHandler.java      ← seats.release with includeBooked=true
├── api-gateway/.../SecurityConfig.java           ← CORS exposes Location + Idempotent-Replayed
├── infra/docker/docker-compose.yml               ← + payment-service, mock-bank
└── scripts/dev.ps1                               ← book [card], cancel, payment, bank; fake-payment removed
```

### 1.1 The payment, end to end

```
booking ──payment.requested──► PaymentEventsListener
                                 │ tx 1: inbox + INSERT payment (PENDING)        ← "intent" recorded first
                                 ▼ (after commit, no transaction open)
                               ResilientBank.charge(key = payment.id)            ← retry + circuit breaker
                                 │
                 ┌───────────────┼─────────────────────────┐
              Done(chargeId)   NotDone(reason)          Unknown(error)
                 │               │                          │
   tx 2: SUCCEEDED + ledger   tx 2: FAILED               tx 2: stay PENDING,
         + outbox               + outbox                   attempts++, next_attempt_at = now + backoff
         payment.succeeded      payment.failed                          │
                                                          PaymentReconciler (every 5 s, ShedLock)
                                                            1. GET /charges/by-key/{payment.id}   "did it happen?"
                                                            2. found → Done / NotDone
                                                               not found → charge again (same key)
                                                               not found for 10 min → give up: FAILED
```

Three rules make "never charged twice" hold:

1. **The bank call is never inside a database transaction.** A transaction that stays open for a 5 s bank call holds a DB connection the whole time, and in a flash sale the pool runs dry. So: record the intent (tx 1), call the bank with no transaction, then record the outcome (tx 2).
2. **Our payment id is the bank's idempotency key.** Any number of retries (Resilience4j, the reconciler, a redelivered Kafka message) charge the card at most once. The bank answers a repeated key with the first charge.
3. **"I don't know" is not "no".** A timeout or a 500 can happen AFTER the bank charged the card (test card `…0341` does exactly that). Marking such a payment FAILED would cancel the booking and keep the money. Instead it stays PENDING and the reconciler finds out.

### 1.2 mock-bank, file by file

| File | Why |
|---|---|
| `TestCard` | The four card numbers from CLAUDE.md. Any other valid-looking number is approved. |
| `Bank` | In-memory `ConcurrentHashMap`s. `charge` uses `computeIfAbsent` on the idempotency key, so two concurrent requests with one key create ONE charge. The same key with a different amount or card is rejected (422), as with Stripe. Refunds are full and one per charge, and are idempotent by their own key. |
| `BankController` | `POST /v1/charges` (requires `Idempotency-Key`): 200 for approved, 402 for declined, and the charge in the body either way. `…0119` sleeps 5 s after charging. `…0341` charges, then answers 500. `MOCK_BANK_FAILURE_RATE` makes a share of approvals answer 503 before charging, to exercise retries and the breaker. `GET /v1/charges/by-key/{key}` is what makes reconciliation possible. |
| no common-lib | The bank is "another company's" system. It shares nothing with us except HTTP. |

### 1.3 payment-service, file by file

| File | Why |
|---|---|
| `BankClient` | `RestClient` on the JDK `HttpClient`: connect timeout 1 s, read timeout 2 s, **pinned to HTTP/1.1**. Otherwise the JDK client tries an h2c upgrade, which some servers (WireMock) answer with broken connections. Maps statuses: 200/402 → `BankCharge`; other 4xx → `BankRejectedException` (our bug, don't retry); 5xx → `BankUnavailableException` (retry). Timeouts surface as Spring's `ResourceAccessException`. |
| `ResilientBank` | `Retry(CircuitBreaker(call))`, built in code from `PaymentProperties`. **Retry:** 3 attempts, 200 ms × 2 backoff, only for `BankUnavailableException`/`ResourceAccessException`. **Breaker:** last 20 calls, at least 10, opens at 50 % failures, stays open 30 s, then 3 trial calls. Retry is the OUTER layer, so each attempt counts in the breaker, and an open breaker (`CallNotPermittedException`) is not retried: it fails fast, which is its purpose. |
| `BankOutcome` | A sealed interface: `Done`, `NotDone`, `Unknown`. The `switch` in `PaymentService.record` must handle all three: the compiler checks it. |
| `Payment` / `Refund` | Entities with a small state machine (`PENDING → SUCCEEDED / FAILED`, `SUCCEEDED → REFUNDED`) and reconciler bookkeeping (`attempts`, `last_error`, `next_attempt_at`). `@Version` guards against the listener and the reconciler recording the same payment at once: the loser's update fails and is ignored, because the winner already recorded it. |
| `LedgerEntry` | Append-only double entry. A charge is DEBIT BANK / CREDIT TICKET_SALES; a refund is the reverse. Every account's debits minus credits must always add up to zero across the ledger: a cheap, strong consistency check that accountants have used for 500 years. |
| `PaymentService` | `register` (tx 1: the payment row; `booking_id UNIQUE` makes a second `payment.requested` for the same booking a no-op), `charge`/`reconcile` (the bank call), `record` (tx 2: outcome + ledger + outbox). The refund methods have the same shape. |
| `PaymentReconciler` | `@Scheduled` + ShedLock. Picks PENDING payments and refunds whose `next_attempt_at` has passed (a partial index keeps this query tiny). |
| `PaymentEventsListener` | Inbox consumer. The bank call happens AFTER the inbox transaction commits. If the service crashes in between, the reconciler picks the payment up, because the PENDING row already exists. |
| `PaymentController` | `GET /api/payments/by-booking/{id}` for the owner or an admin (anyone else gets 404, as in booking-service). Shows the card's last 4 digits only. |

### 1.4 Idempotency-Key (booking-service `IdempotentRequests`)

The client generates a UUID per user action and sends it with the request. If the response is lost (timeout, flaky network, double click), it resends the SAME request with the SAME key.

```
BEGIN
  INSERT INTO idempotency_key (user_id, idem_key, request_hash, created_at) ... ON CONFLICT DO NOTHING
  1 row  → first time: run the action (same transaction), UPDATE ... SET response = <json>
  0 rows → seen before: hash differs → 422 idempotency-key-reused
                        hash same   → return stored response, header Idempotent-Replayed: true
COMMIT
```

- **Two retries at the same instant:** the second INSERT finds the first one's uncommitted row and **waits** (that's how Postgres unique indexes work). When the first commits, the second sees "0 rows" and replays. If the first rolls back, the second's INSERT succeeds and it runs the action itself. No `IN_PROGRESS` state, no Redis, no timeouts to tune: that's why the README's original Redis design was replaced.
- **The fingerprint** is SHA-256 of `operation + body`. The operation includes the booking id for `/pay`, so a key reused on another booking is a 422 too. Hashing also means the card token isn't stored in the key table.
- **Errors aren't stored:** a 409 rolls the transaction back, the key disappears, and retrying later (e.g. once the seats are held) works.
- **Keys are per user:** two users who pick the same UUID don't collide, and nobody can fetch someone else's stored response.
- `IdempotencyKeyCleanup` deletes keys older than 24 h (ShedLock, hourly).
- `/cancel` needs no key: cancelling twice already gives the same result.

### 1.5 Cancelling a CONFIRMED booking

`CONFIRMED` is no longer final:

```
CONFIRMED ──/cancel──► REFUND_PENDING ──payment.refunded──► REFUNDED (+ booking.cancelled, reason REFUNDED)
                         │
                         ├─ seats.release { includeBooked: true }  → inventory: BOOKED → AVAILABLE, Redis keys deleted
                         └─ payment.refund-requested               → payment: bank refund (key = refund id) + ledger
```

- **`includeBooked` is an explicit flag.** An ordinary `seats.release` only touches HELD seats, so a late or duplicate release (e.g. `LATE_HOLD_FOR_...`) can never undo a sale. Only the refund path frees BOOKED seats. `Boolean` (not `boolean`) keeps old messages without the field readable: Jackson 3 refuses a missing primitive.
- **Cancel is idempotent:** on `REFUND_PENDING`/`REFUNDED`/`CANCELLED` it just returns the booking. A second click doesn't send a second refund request. Payment's `refund.payment_id UNIQUE` is the second line of defence.
- `PAYMENT_PENDING` and `CONFIRMING` still can't be cancelled: the money is in flight.
- `payment.refunded` for something else (a duplicate charge, a late payment) only adds a history note.

### 1.6 Retry topics and dead-letter topics (common-lib)

Before, a failing message was retried 3 times in place, BLOCKING its partition, and then logged and skipped (lost). Now:

```
seats.held ──fails──► seats.held-retry ──2 s later, up to 3 more attempts──► seats.held-dlt ──► DeadLetterLogger
```

- **The partition isn't blocked:** the failed message moves to the retry topic and the main consumer continues with the next one.
- **Nothing is lost:** after 4 attempts the message sits in `<topic>-dlt`, with headers that say why (exception, original topic, offset), where it can be inspected in Kafka UI and replayed.
- **`JacksonException` skips the retries:** a message that isn't valid JSON will never become valid.
- **One retry topic per topic** (`SINGLE_TOPIC`, fixed 2 s backoff), not one per attempt. That's enough for us and halves the topic count.
- Configured once, as a `RetryTopicConfiguration` bean, so every `@KafkaListener` in every service gets it.

**Trade-off:** a message on the retry topic can now be processed AFTER later messages of the same booking. That's acceptable only because every saga handler already checks the current status first (Stage 3, rule #1).

### 1.7 Tests (113 in total, all run by `mvn verify`)

| Test | Proves |
|---|---|
| `BankApiTest` (mock-bank, 6) | Same key → one charge; declined → 402 and remembered; lost-response card charges but answers 500; unknown key → 404; refund idempotent and once per charge; missing key / bad card → 400 |
| `ResilientBankTest` (4, unit) | A blip is retried; timeouts retried 3× then thrown; a rejection is NOT retried and doesn't trip the breaker; the breaker opens after enough failures |
| `PaymentFlowIT` (7, WireMock + Testcontainers) | Success with the right key and ledger; decline → one POST, CARD_DECLINED; **lost response → reconciled to SUCCEEDED, 3 POSTs all with the same key**; timeout → reconciled; three `payment.requested` → one charge; refund balances the ledger to zero; a refund retried until the bank is back |
| `BookingSagaIT` (20, +9) | Cancel CONFIRMED → REFUND_PENDING → REFUNDED with exactly one refund request even after two clicks; unrelated refund only noted; create replayed with the same key; 422 on a different body; keys are per user; missing/invalid key → 400; double "Pay" → one `payment.requested`; a rejected request doesn't use up its key; invalid card → 400; **poison message → `seats.held-dlt` and the next message still processed** |
| `BookingTest` (7, +1) | CONFIRMED can only go to REFUND_PENDING → REFUNDED |
| `BookingCommandsIT` (11, +1) | An ordinary release leaves BOOKED seats alone; `includeBooked=true` frees them and they can be sold again |
| Stage 1–3 tests | Still green, including the Stage 2 poison-pill test, which now goes through the DLT |

WireMock plays the bank in `PaymentFlowIT`, so every bank behaviour (500, slow, 503 then OK) is scripted exactly, and the test can count the requests and check their headers.

---

## 2. Run it (Windows)

### 2.1 Build and test

```powershell
.\mvnw.cmd clean verify          # or: .\scripts\dev.ps1 test   (Docker must be running: Testcontainers)
```

### 2.2 Pay for real (well, against the mock bank)

```powershell
.\scripts\dev.ps1 app-up                      # builds + starts infra and all 6 services (+ mock-bank)
.\scripts\dev.ps1 status                      # wait until everything is (healthy)
.\scripts\dev.ps1 seed                        # prints a Show id
.\scripts\dev.ps1 book <showId>               # card 4111…: → CONFIRMED in ~2 s
.\scripts\dev.ps1 payment <bookingId>         # payment, ledger: DEBIT BANK / CREDIT TICKET_SALES
.\scripts\dev.ps1 cancel <bookingId>          # → REFUND_PENDING → REFUNDED, seats AVAILABLE again
```

The test cards (verified live, results below):

```powershell
.\scripts\dev.ps1 book <showId> 4000000000000002   # → CANCELLED, PAYMENT_FAILED: CARD_DECLINED
.\scripts\dev.ps1 book <showId> 4000000000000119   # 5 s bank delay > 2 s timeout → retried → PENDING
                                                   #   → reconciler finds the charge → CONFIRMED
.\scripts\dev.ps1 book <showId> 4000000000000341   # charged, answer lost (500) → reconciler → CONFIRMED
.\scripts\dev.ps1 bank                             # the bank's view: ONE charge per booking
```

Verified: the four bookings ended CONFIRMED→REFUNDED, CANCELLED, CONFIRMED, CONFIRMED. The bank recorded exactly 4 charges even though the slow and lost-response cards were POSTed several times. All four outboxes were empty, and the ledger nets to zero (`BANK +100000`, `TICKET_SALES −100000` for the two bookings still paid).

Watch the circuit breaker: start with a flaky bank and book a few times.

```powershell
$env:MOCK_BANK_FAILURE_RATE = "0.5"; .\scripts\dev.ps1 app-up
.\scripts\dev.ps1 logs payment-service             # "Bank call failed, retry #1", "Bank circuit breaker: CLOSED_TO_OPEN"
```

### 2.3 Idempotency by hand

```powershell
$tok = (Invoke-RestMethod -Method Post -Uri http://localhost:8180/realms/flashseat/protocol/openid-connect/token `
        -Body @{grant_type='password';client_id='flashseat-dev';username='user1';password='password'}).access_token
$h = @{ Authorization = "Bearer $tok"; 'Idempotency-Key' = [guid]::NewGuid().ToString() }
$body = '{"showId":"<showId>","seatIds":["<a free seatId>"]}'
1..2 | ForEach-Object { $r = Invoke-WebRequest -UseBasicParsing -Method Post http://localhost:8080/api/bookings -Headers $h `
        -ContentType application/json -Body $body; "$($r.StatusCode) replayed=$($r.Headers['Idempotent-Replayed']) $(($r.Content|ConvertFrom-Json).id)" }
# 202 replayed=false <id>
# 202 replayed=true  <same id>
```

### 2.4 Look around

- **Kafka UI** (http://localhost:8089): new topics `payment.refunded`, and a `-retry` and `-dlt` for every consumed topic.
- **Payments:** `docker exec flashseat-postgres-1 psql -U flashseat -d payment_db -c "SELECT id, status, attempts, last_error FROM payment"`
- **Ledger balance:** `... -d payment_db -c "SELECT account, sum(CASE direction WHEN 'DEBIT' THEN amount_paise ELSE -amount_paise END) FROM ledger_entry GROUP BY account"`
- **Stored idempotency keys:** `... -d booking_db -c "SELECT user_id, idem_key, response->>'status' FROM idempotency_key"`
- Swagger UI: http://localhost:8085/swagger-ui.html (payment).

### 2.5 Troubleshooting

| Symptom | Cause / fix |
|---|---|
| `POST /api/bookings` → 400 | The `Idempotency-Key` header is missing or not a UUID. `dev.ps1 book` sends one. |
| 422 `idempotency-key-reused` | The same key was sent with a different body or for another booking. Generate a new key for every new action. |
| `/pay` → 400 `cardToken` | The body must be `{"cardToken":"4111 1111 1111 1111"}` (12–19 digits, spaces allowed). |
| A booking stays `PAYMENT_PENDING` for a while | The bank's answer was lost or timed out. The reconciler (every 5 s, backing off up to 2 min) settles it. See `payment <bookingId>`: `attempts` and `lastError`. |
| `CircuitBreaker 'bank' is OPEN` in payment logs | Many recent bank calls failed (e.g. the slow and lost cards back to back: 6 failures out of the 10-call minimum). New calls fail fast for 30 s; the reconciler finishes the payments afterwards. Intended behaviour. |
| Booking stays `REFUND_PENDING` | payment-service is down or the bank refused the refund. A refused refund is logged as `REFUSED by the bank ... Needs manual follow-up` (should never happen for a real charge). |
| A message in `<topic>-dlt` | Its handler failed 4 times or it wasn't JSON. The headers in Kafka UI show the exception. Fix the cause, then replay it to the original topic. |
| `ShowCreatedToSeatMapIT` timed out once in a full build | Seen once: Docker's port forwarding to the Testcontainers Kafka stalled for 30 s (`API_VERSIONS` request timeouts in the log). A rerun passed. Not caused by the code. |

---

## 3. Check your understanding (interview questions)

1. **The bank call times out. Why don't you mark the payment FAILED?**
   A timeout says nothing about what the bank did. It may have charged the card and the answer got lost (test card `…0341`). FAILED would cancel the booking and keep the customer's money. So it's UNKNOWN: the payment stays PENDING, and the reconciler asks the bank by idempotency key before doing anything else.
2. **How do you make sure a card is never charged twice, even with retries in three different places?**
   Every attempt for one payment uses the same idempotency key (our payment id), so the bank returns the first charge instead of creating another. `booking_id UNIQUE` means one payment per booking, and the inbox drops redelivered messages. The reconciler asks "does a charge with this key exist?" before charging again.
3. **Why is the bank call not inside a `@Transactional` method?**
   A transaction would hold a DB connection (and row locks) for the whole call, up to seconds. Under load the connection pool runs out. Worse, a rollback can't un-charge a card. So: tx 1 records the intent, the call runs without a transaction, tx 2 records the outcome. A crash between them leaves a PENDING row, which the reconciler finishes.
4. **Explain retry and circuit breaker, and why their order matters.**
   Retry handles short blips: a few attempts with exponential backoff, only for errors that can succeed later (5xx, timeouts), never for 4xx. The breaker handles long outages: after 50 % failures it stops calling for 30 s, so we fail fast instead of piling up waiting threads, and the bank gets room to recover. With Retry outside the breaker, every attempt is counted, and an open breaker isn't retried.
5. **How does your Idempotency-Key implementation handle two identical requests arriving at the same moment?**
   Both `INSERT ... ON CONFLICT DO NOTHING` the key. The second blocks on the first's uncommitted row. When the first commits (with the stored response), the second gets 0 rows and replays it. If the first rolls back, the second's insert succeeds and it does the work. The database's unique-index locking is the mutex.
6. **Why store a hash of the request with the key?**
   To catch a client bug: the same key reused for a DIFFERENT request. Replaying the old response would silently ignore the new request. We answer 422 instead. The hash covers the operation too (the booking id for `/pay`), and it avoids storing the card token.
7. **What is a dead-letter topic, and why retry topics instead of retrying in place?**
   A DLT is where a message goes after it has failed for good, so it's kept for inspection and replay instead of lost. Retrying in place blocks the whole partition: every booking behind it waits. Retry topics move the message aside and retry it later. The cost is ordering: the retried message may now run after newer ones. Our handlers check the current state, so they tolerate that.
8. **What's a double-entry ledger and why bother in a ticketing system?**
   Every money movement is two entries, a debit and a credit of the same amount. A charge debits BANK and credits TICKET_SALES, and a refund reverses it. Debits and credits must always balance, so a bug that loses or duplicates money shows up as an imbalance. It's append-only: corrections are new entries, so you get a full audit trail.
9. **How does cancelling a CONFIRMED booking avoid freeing seats that were sold to someone else?**
   Inventory frees BOOKED seats only when `includeBooked=true`, and only those whose `booking_id` is this booking. The ordinary release (used by every other compensation) touches only HELD seats, so a late or duplicate message can't undo a sale. The Redis keys are deleted only if their value is this booking id.
10. **Your mock bank is in-memory. What changes with a real provider like Razorpay or Stripe?**
    The client side barely changes: the same idempotency key, timeouts, retry/breaker, and reconciliation by key or reference. Added would be webhooks (the provider pushes the final status, which is faster than polling), signature verification on them, a provider-side token instead of a card number (keeps us out of PCI scope), and partial refunds.

---

## 4. What's next: Stage 5

- **waiting-room-service** (8082): a Redis sorted-set queue for high-demand shows, admitting N users per second and issuing a short-lived admission JWT. The gateway checks it on booking calls.
- **Gateway rate limiting** with the Redis token bucket (per user, and per IP for anonymous calls).
- **SSE:** live queue position, and live seat-map changes from `seats.released` / holds.
