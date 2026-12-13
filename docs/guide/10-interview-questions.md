# 10. Interview questions

The questions at the end of each chapter are about single services. This page has the ones about the whole project. Practise out loud: first one or two sentences, then details only if they ask.

## About the project

**Tell me about your project.**
Use the [one-minute version](README.md#the-project-in-one-minute-learn-this-by-heart). Then stop and let them ask.

**What was the hardest problem?**
> "The load test showed that booking-service started but didn't answer anybody. A thread dump showed 55 Kafka threads, all waiting for the logging lock. They were virtual threads, waiting inside `synchronized`. On Java 21 that blocks the real thread below. All of them were blocked, so the thread whose turn it was couldn't run. I moved the Kafka listeners to platform threads and wrote a test so it can't come back."

This is a strong story: a symptom, a tool, a cause, a fix, a test.

**What did the load test bring?**
> "Before: with 1,000 users, 156 to 310 got tickets, and most of the rest got no answer. After: 880 to 898, and nobody was stuck. About 900 is the maximum, because 10% of the cards are declined on purpose. The data was correct even before. What I fixed was speed and stability."

**What would you do differently?**
Name something real. For example: "I would load-test earlier. The garbage collector and the missing request limit were there from the start, and I only found them in stage 8."

## About the architecture

**Why microservices? Wouldn't one application be enough?**
Be honest: for this size, yes, one application would be simpler. I chose microservices to learn the hard parts: sagas, outbox, failures between services. A good reason in real life: the seat service needs much more power during a sale than the catalog.

**Why Kafka and not RabbitMQ?**
Kafka keeps messages after they are read, so two services can read the same topic independently, and messages can be read again. It also keeps the order per key. RabbitMQ would work too, and is better for complex routing.

**How do you keep the order of messages?**
The booking id is the key. The same key goes to the same partition, which is read by one thread. Between *different* topics there is no order, so the saga checks the booking's state first.

**What is eventual consistency? Where does the user see it?**
The services agree after a moment, not at once. After clicking "Book", the user sees "Reserving your seats…" until inventory has answered.

**Which parts can run several times at once?**
All our services except the mock bank. State is in Postgres or Redis, not in memory. Kafka shares the partitions between instances, ShedLock keeps jobs from running twice, and Redis pub/sub brings seat changes to every instance. I haven't tested this with several instances yet. That comes with Kubernetes.

**What happens if … is down?**

| Down | Effect |
|---|---|
| Kafka | Bookings are accepted and wait in the outbox. Afterwards it continues; bookings that waited too long expire |
| Redis | No rate limit. New bookings get 503 from the gateway. No holds |
| Postgres | Nothing works that needs data. It's the single source of truth |
| Payment | Bookings wait in PAYMENT_PENDING until the hold is over, then expire. Money taken too late is refunded |
| The bank | Payments stay PENDING; the circuit breaker stops the calls; the reconciler finishes later |
| Keycloak | Nobody new can log in. Existing tokens work until they expire (15 minutes) |

## About Java and Spring

**What are virtual threads?**
Very light threads from Java 21. When one waits, for example for the database, the real thread does something else. We use them for HTTP requests. They don't make calculations faster.

**What problem did they cause?**
Two. Pinning (see above), and the missing limit: normal Tomcat has 200 threads, so request 201 waits. With virtual threads all start at once, and the memory was full. Now at most 200 run at the same time.

**`@Transactional` or `TransactionTemplate`?**
`@Transactional` covers the whole method. `TransactionTemplate` covers exactly the lines I choose. Payment needs that: save, *then* call the bank without a transaction, then save.

**What does `@Version` do?**
When saving, Hibernate adds `WHERE version = 5`. If somebody changed the row in between, no row matches and an error is thrown, so nothing is overwritten silently.

**Why constructor injection?**
The fields can be `final`, nothing can be missing, and in a test I can simply call the constructor.

**What is new in Spring Boot 4 that you noticed?**
Some starters have new names, and it uses Jackson 3. There, a missing value for a `boolean` is an error, so optional fields in messages must be `Boolean`.

---

## What is missing: say it yourself

Interviewers look for weak points. If you name them first, it shows that you understand the system. These are the real ones:

| What is missing | What to say |
|---|---|
| **There is no notification service.** The README describes one, but it was never built. `booking.confirmed` and `booking.cancelled` are sent, and nobody reads them | "It's planned. Because everything goes through events, I can add it without changing booking-service." Never claim that the app sends booking emails |
| The inbox table is never cleaned up | "Rows older than Kafka's retention time could be deleted, like the outbox does" |
| Redis keys of sold seats never expire | "They should expire after the show" |
| The card number is stored and sent through Kafka | "It's a test card that plays the role of a token. With a real provider, the browser gives the card to the provider, and we only see a token" |
| Gateway and waiting room share one secret | "So the gateway could also create admission tokens. With RS256 it could only check them" |
| One admission can be used for several bookings within 10 minutes | "A limit of seats per user and show would be the next rule" |
| Kafka, Postgres and Redis run only once | "Fine on a laptop. In production: three Kafka brokers, and a replica for Postgres" |
| A show can't be changed or cancelled | "It needs a new event, and refunds for all its bookings" |
| Never tested with several instances or on a server | "Deployment is the next stage" |
| The README is the original design, and some of it was not built: the decision records in `docs/adr/`, `docs/architecture.md`, and the Helm and CI/CD folders (stage 9) | Know this if somebody opens the repository. The reasons for the decisions are in the stage documents |

## The numbers to remember

| What | Value |
|---|---|
| Hold time | 7 minutes (420 s) |
| Seats per booking | at most 6 |
| Let in per second | 50 |
| Admission token valid | 10 minutes |
| Rate limit | 10 requests/s per user, bursts of 20 |
| Outbox checked | every 50 ms |
| Retries of a Kafka message | 4 attempts, 2 s apart, then dead letter |
| Bank timeout | 2 s, 3 attempts |
| Kafka partitions per topic | 6 |
| Database connections | 20 each for booking, inventory and payment |
| Load test | 2,000 users in 10 s, 500 seats sold, 0 errors, `POST /bookings` p95 292 ms |
| Tests | 161 Java, 19 frontend |

## More practice

Each stage document ends with 10 questions and answers:
[1 Foundation](../stages/01-foundation.md) ·
[2 Catalog and inventory](../stages/02-catalog-inventory.md) ·
[3 Booking saga](../stages/03-booking-saga.md) ·
[4 Payments](../stages/04-payments.md) ·
[5 Waiting room](../stages/05-waiting-room.md) ·
[6 Frontend](../stages/06-frontend.md) ·
[7 Observability](../stages/07-observability.md) ·
[8 Load testing](../stages/08-load-testing.md)
