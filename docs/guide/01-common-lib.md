# 1. Common library (`common-lib`)

Code that every service needs, written once. It isn't a service: it is a jar that the others include as a dependency.

## The most important idea: outbox and inbox

**The problem.** Booking must do two things: save the booking in Postgres **and** send a message to Kafka. If the service crashes between the two, the booking exists but nobody ever holds the seats. A database transaction can't include Kafka. This is called the *dual write problem*.

**The solution has two halves:**

```
booking-service, one transaction          inventory-service, one transaction
┌───────────────────────────────┐         ┌────────────────────────────────────┐
│ INSERT booking                │  relay  │ INSERT processed_event (event id)  │
│ INSERT outbox_event (message) │ ──────► │ hold the seats                     │
│                               │  Kafka  │ INSERT outbox_event (the answer)   │
└───────────────────────────────┘         └────────────────────────────────────┘
```

- **Outbox (sending):** the message is saved as a row, in the same transaction. Both are saved or neither. A job sends the rows to Kafka every 50 ms and marks them as sent.
- **Inbox (receiving):** the job may crash after sending but before marking. Then it sends again. So messages are never lost, but **can arrive twice**. The receiver therefore saves the id of each message it processes. If the id is already there, it skips the message.

In an interview: *"At-least-once delivery plus an idempotent consumer. The result is as if every message was processed exactly once."*

## The files

### Outbox and inbox

| File | What it does | Why it is like this |
|---|---|---|
| [OutboxWriter](../../common-lib/src/main/java/dev/flashseat/common/outbox/OutboxWriter.java) | Saves a message as a row in `outbox_event` | `Propagation.MANDATORY`: throws an error if no transaction is open. A message in its own transaction would bring the dual write problem back |
| [OutboxRelay](../../common-lib/src/main/java/dev/flashseat/common/outbox/OutboxRelay.java) | Every 50 ms: reads unsent rows, sends them, marks them as sent. Deletes old rows after one day | Stops at the first failure, so the order stays right. `FOR UPDATE SKIP LOCKED` keeps two relays from taking the same rows |
| [OutboxTracing](../../common-lib/src/main/java/dev/flashseat/common/outbox/OutboxTracing.java) | Saves the trace id with the row and continues the trace when sending | Sending happens later on another thread. Without this, one booking would be a dozen separate traces |
| [Inbox](../../common-lib/src/main/java/dev/flashseat/common/inbox/Inbox.java) | `processOnce(eventId, consumer, work)`: runs the work only if the id is new | `INSERT ... ON CONFLICT DO NOTHING` in the same transaction as the work. If the work fails, the id disappears too, and a retry works |

### Messages

| File | What it does |
|---|---|
| [Topics](../../common-lib/src/main/java/dev/flashseat/common/event/Topics.java) | The names of all Kafka topics as constants. A typo becomes a compile error |
| [SagaEvents](../../common-lib/src/main/java/dev/flashseat/common/event/SagaEvents.java) | The content of every saga message, as small records. This is the contract between the services |
| [ShowCreated](../../common-lib/src/main/java/dev/flashseat/common/event/ShowCreated.java) | The message "a new show exists", with all seats and prices, so inventory never has to ask the catalog |
| [EventEnvelope](../../common-lib/src/main/java/dev/flashseat/common/event/EventEnvelope.java) | The wrapper around each message: id, type, time, version, content. (Its `traceId` field is always empty: tracing uses the Kafka header `traceparent` instead) |
| [EventEnvelopes](../../common-lib/src/main/java/dev/flashseat/common/event/EventEnvelopes.java) | Turns the JSON back into the right Java type |

Good detail to know: `SeatsRelease.includeBooked` was added later. It's a `Boolean`, not a `boolean`, so old messages without the field can still be read. **Add fields, never rename or remove them.**

### Kafka setup

| File | What it does | Why |
|---|---|---|
| [EnableFlashSeatMessaging](../../common-lib/src/main/java/dev/flashseat/common/messaging/EnableFlashSeatMessaging.java) | The annotation on a service's main class that switches on outbox, inbox and scheduled jobs | Switched on deliberately, because the service must also create the tables |
| [MessagingConfiguration](../../common-lib/src/main/java/dev/flashseat/common/messaging/MessagingConfiguration.java) | Creates those beans, plus ShedLock and the metric "messages waiting in the outbox" | **ShedLock:** with three copies of a service, a scheduled job runs on only one of them. The lock is a row in the database |
| [KafkaRetryConfiguration](../../common-lib/src/main/java/dev/flashseat/common/messaging/KafkaRetryConfiguration.java) | What happens when processing a message fails: wait 2 s and retry, 4 attempts in all, then move it to the dead-letter topic | The message goes to a separate retry topic, so it doesn't block the ones behind it. Also runs the listeners on platform threads (see below) |
| [TopicDeclarations](../../common-lib/src/main/java/dev/flashseat/common/messaging/TopicDeclarations.java) | Creates topics with 6 partitions | 6 partitions = at most 6 consumers at the same time per service |

**Why platform threads for Kafka?** In the load test, booking-service froze. On Java 21, a virtual thread that waits inside `synchronized` keeps its real thread busy ("pinning"). All listeners waited for the logging lock, all real threads were taken, and nothing could move. Platform threads don't have this problem.

### Errors

| File | What it does |
|---|---|
| [FlashSeatException](../../common-lib/src/main/java/dev/flashseat/common/error/FlashSeatException.java) | The parent of all our business errors: HTTP status, a short type such as `seats-unavailable`, a title |
| [ResourceNotFoundException](../../common-lib/src/main/java/dev/flashseat/common/error/ResourceNotFoundException.java) | 404: doesn't exist |
| [ForbiddenException](../../common-lib/src/main/java/dev/flashseat/common/error/ForbiddenException.java) | 403: exists, but isn't yours |
| [ConflictException](../../common-lib/src/main/java/dev/flashseat/common/error/ConflictException.java) | 409: doesn't fit the current state, e.g. paying twice |
| [BusinessRuleException](../../common-lib/src/main/java/dev/flashseat/common/error/BusinessRuleException.java) | 422: understood, but against a rule, e.g. 7 seats |
| [GlobalExceptionHandler](../../common-lib/src/main/java/dev/flashseat/common/error/GlobalExceptionHandler.java) | Turns every error into the same JSON format (RFC 7807). Unexpected errors are logged in full, but the client only sees "something went wrong" |

### Login

| File | What it does |
|---|---|
| [KeycloakRealmRoleConverter](../../common-lib/src/main/java/dev/flashseat/common/security/KeycloakRealmRoleConverter.java) | Keycloak writes roles into `realm_access.roles`. Spring doesn't know that place. This turns `ADMIN` into `ROLE_ADMIN` |
| [KeycloakJwt](../../common-lib/src/main/java/dev/flashseat/common/security/KeycloakJwt.java) | Uses that converter, the same way in every service |
| [CurrentUser](../../common-lib/src/main/java/dev/flashseat/common/security/CurrentUser.java) | A small record: user id, name, is admin. The services work with this and don't depend on Spring Security |

### Automatic configuration

Spring Boot finds these through [org.springframework.boot.autoconfigure.AutoConfiguration.imports](../../common-lib/src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports). A service gets them just by including the jar.

| File | What it does |
|---|---|
| [CommonAutoConfiguration](../../common-lib/src/main/java/dev/flashseat/common/autoconfigure/CommonAutoConfiguration.java) | A `Clock` bean. Tests can replace it and control the time |
| [CommonWebAutoConfiguration](../../common-lib/src/main/java/dev/flashseat/common/autoconfigure/CommonWebAutoConfiguration.java) | Registers the error handler, but not in the gateway, which is reactive |
| [ObservabilityAutoConfiguration](../../common-lib/src/main/java/dev/flashseat/common/autoconfigure/ObservabilityAutoConfiguration.java) | Only real work starts a trace (requests, Kafka messages). The outbox job every 50 ms doesn't |
| [RequestLimitAutoConfiguration](../../common-lib/src/main/java/dev/flashseat/common/autoconfigure/RequestLimitAutoConfiguration.java) | At most 200 requests at the same time per service; the rest wait. Virtual threads had removed the old limit, and memory ran out |
| [WaitingRoomContract](../../common-lib/src/main/java/dev/flashseat/common/waitingroom/WaitingRoomContract.java) | What the gateway and the waiting room must agree on: Redis key names and the token format |
| [flashseat-observability.yml](../../common-lib/src/main/resources/flashseat-observability.yml) | Shared settings for tracing and metrics |
| [pom.xml](../../common-lib/pom.xml) | The dependencies of the library. Most are `optional`, so the gateway doesn't get servlet or database code |

## Can you explain it?

1. What is the dual write problem, and how does the outbox solve it?
2. Why do we still need an inbox?
3. A message can't be read because its JSON is broken. What happens?
4. Why not just use Kafka transactions?
5. What does ShedLock do?

<details><summary>Short answers</summary>

1. Two systems can't be changed atomically. We write the message into our own database, in the same transaction, and send it afterwards.
2. The relay can send a message twice if it crashes at the wrong moment. The inbox makes the second one harmless.
3. It goes straight to the dead-letter topic without retries, because retrying can't fix it. An alert fires, and a human looks at it.
4. They make Kafka-to-Kafka work atomic. Our change is in Postgres, which isn't part of a Kafka transaction.
5. It makes sure that a scheduled job runs on one instance only, with a lock row in the database.

</details>
