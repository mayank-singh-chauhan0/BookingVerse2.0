# 9. Infrastructure, scripts and tests

## Docker (`infra/docker`)

| File | What it does |
|---|---|
| [docker-compose.yml](../../infra/docker/docker-compose.yml) | Starts everything, 20 containers. Each has a memory limit, or one greedy container could take the whole machine down |
| [docker-compose.untuned.yml](../../infra/docker/docker-compose.untuned.yml) | The old settings from before the tuning, to measure "before" again |
| [init.sql](../../infra/docker/postgres/init.sql) | Creates one database per service |
| [flashseat-realm.json](../../infra/docker/keycloak/flashseat-realm.json) | Keycloak: roles, test users, and two clients. The website's client uses PKCE. `flashseat-dev` accepts passwords directly and is only for scripts |
| [.env.example](../../.env.example) | Template for your own passwords. The real `.env` never goes into git |

**What the tools are for:**

| Tool | Job |
|---|---|
| Postgres | The truth: bookings, seats, payments |
| Redis | Fast and short-lived: holds, queue, rate limit, live updates |
| Kafka | Messages between the services |
| Keycloak | Login |
| Kafka UI, Mailpit | Look at Kafka messages; catch test emails |

## Monitoring (`infra/docker/observability`)

Three questions, three tools:

| Question | Tool | How |
|---|---|---|
| Is something wrong? | **Metrics** (Prometheus) | Fetches numbers from each service every 15 s |
| Where is the time lost? | **Traces** (Jaeger) | One payment = one trace through four services |
| What exactly happened? | **Logs** (Loki) | Each line of a traced request carries the trace id, so you can jump from the log to the trace |

| File | What it does |
|---|---|
| [prometheus.yml](../../infra/docker/observability/prometheus/prometheus.yml) | Which services are asked |
| [alerts.yml](../../infra/docker/observability/prometheus/alerts.yml) | Six alarms: service down, many errors, outbox growing, Kafka behind, bank blocked, dead letters |
| [alertmanager.yml](../../infra/docker/observability/alertmanager/alertmanager.yml) | Groups alarms and sends them by email (to Mailpit) |
| [loki.yml](../../infra/docker/observability/loki/loki.yml) | Stores logs for three days |
| [config.alloy](../../infra/docker/observability/alloy/config.alloy) | Collects the logs of all containers. The services know nothing about it |
| [datasources.yml](../../infra/docker/observability/grafana/provisioning/datasources/datasources.yml), [dashboards.yml](../../infra/docker/observability/grafana/provisioning/dashboards/dashboards.yml) | Set up Grafana without clicking |
| [flashseat-business.json](../../infra/docker/observability/grafana/dashboards/flashseat-business.json) | Dashboard: bookings, payments, queue |
| [flashseat-services.json](../../infra/docker/observability/grafana/dashboards/flashseat-services.json) | Dashboard: requests, errors, response times, memory |

## Scripts

| File | What it does |
|---|---|
| [dev.ps1](../../scripts/dev.ps1) | Daily work: start, stop, demo data, test booking, logs. `help` shows everything |
| [load-test.ps1](../../scripts/load-test.ps1) | Load tests, then the audit |
| [flashseat.js](../../load-tests/k6/lib/flashseat.js) | Helper functions for the load tests |
| [prepare-users.js](../../load-tests/k6/prepare-users.js) | Creates thousands of test users and logs them in beforehand |
| [flash-sale-spike.js](../../load-tests/k6/flash-sale-spike.js) | **The flash sale:** everybody queues, books and pays |
| [steady-browse.js](../../load-tests/k6/steady-browse.js) | Only looks at seat maps, at a steady rate |
| [idempotency-retry.js](../../load-tests/k6/idempotency-retry.js) | The same request 10 times at once |

## Project files

| File | What it does |
|---|---|
| [pom.xml](../../pom.xml) | The parent: lists the modules and sets all versions in one place |
| [mvnw](../../mvnw), [mvnw.cmd](../../mvnw.cmd), [maven-wrapper.properties](../../.mvn/wrapper/maven-wrapper.properties) | Maven without installing it |
| [README.md](../../README.md) | The full design |
| [CLAUDE.md](../../CLAUDE.md) | Project rules and progress |
| [.gitignore](../../.gitignore), [.gitattributes](../../.gitattributes) | What doesn't go into git; line endings for Windows and Linux |
| [docs/stages](../stages/) | How it was built, stage by stage, each with 10 interview questions |
| [docs/load-test-results](../load-test-results/README.md) | The measurements |

---

## Tests

161 Java tests, and 19 for the frontend.

| Kind | Name ends with | Uses |
|---|---|---|
| Unit test | `Test` | No Docker, fast |
| Integration test | `IT` | Real Postgres, Kafka and Redis in Docker (**Testcontainers**) |

**Why the real thing and not H2?** `SKIP LOCKED`, `ON CONFLICT` and Lua scripts don't work, or work differently, in a fake. We would be testing something else.

### The tests to mention in an interview

| Test | Proves |
|---|---|
| [SeatHoldConcurrencyIT](../../inventory-service/src/test/java/dev/flashseat/inventory/seat/SeatHoldConcurrencyIT.java) | 500 threads want one seat: **exactly one** gets it. Also with Postgres alone, and after Redis lost its data |
| [BookingSagaIT](../../booking-service/src/test/java/dev/flashseat/booking/saga/BookingSagaIT.java) | The whole saga: success, declined card, late payment, cancelling, retries, broken messages (20 tests) |
| [PaymentFlowIT](../../payment-service/src/test/java/dev/flashseat/payment/PaymentFlowIT.java) | A lost answer becomes a success, not a failure. Three requests, one charge |
| [WaitingRoomFilterIT](../../api-gateway/src/test/java/dev/flashseat/gateway/WaitingRoomFilterIT.java) | Foreign, expired and forged admission tokens are rejected |

### All the others

| File | Tests |
|---|---|
| [GatewaySecurityIntegrationTest](../../api-gateway/src/test/java/dev/flashseat/gateway/GatewaySecurityIntegrationTest.java), [GatewayAuthenticatedAccessTest](../../api-gateway/src/test/java/dev/flashseat/gateway/GatewayAuthenticatedAccessTest.java) | Who gets in, who doesn't, CORS |
| [RateLimitIT](../../api-gateway/src/test/java/dev/flashseat/gateway/RateLimitIT.java) | Too many requests → 429, each user counted separately |
| [CorrelationIdFilterTest](../../api-gateway/src/test/java/dev/flashseat/gateway/filter/CorrelationIdFilterTest.java), [WaitingRoomGatewayFilterFactoryTest](../../api-gateway/src/test/java/dev/flashseat/gateway/filter/WaitingRoomGatewayFilterFactoryTest.java) | The request id; Redis down → 503 |
| [GlobalExceptionHandlerTest](../../common-lib/src/test/java/dev/flashseat/common/error/GlobalExceptionHandlerTest.java), [GlobalExceptionHandlerMvcTest](../../common-lib/src/test/java/dev/flashseat/common/error/GlobalExceptionHandlerMvcTest.java) | Each error gets the right status and reveals nothing internal |
| [KeycloakRealmRoleConverterTest](../../common-lib/src/test/java/dev/flashseat/common/security/KeycloakRealmRoleConverterTest.java) | Reading the roles |
| [ObservabilityAutoConfigurationTest](../../common-lib/src/test/java/dev/flashseat/common/autoconfigure/ObservabilityAutoConfigurationTest.java), [OutboxTracingTest](../../common-lib/src/test/java/dev/flashseat/common/outbox/OutboxTracingTest.java) | Traces start in the right places and survive the outbox |
| [OutboxRelayDrainTest](../../common-lib/src/test/java/dev/flashseat/common/outbox/OutboxRelayDrainTest.java) | The relay empties its backlog and knows when to stop |
| [KafkaRetryConfigurationTest](../../common-lib/src/test/java/dev/flashseat/common/messaging/KafkaRetryConfigurationTest.java) | Listeners run on platform threads, so the deadlock can't come back |
| [RequestLimitAutoConfigurationTest](../../common-lib/src/test/java/dev/flashseat/common/autoconfigure/RequestLimitAutoConfigurationTest.java) | Never more requests at once than allowed |
| [CatalogApiIT](../../event-catalog-service/src/test/java/dev/flashseat/catalog/CatalogApiIT.java), [VenueTest](../../event-catalog-service/src/test/java/dev/flashseat/catalog/venue/domain/VenueTest.java) | The catalog API and its rules; creating seats |
| [WaitingRoomIT](../../waiting-room-service/src/test/java/dev/flashseat/waitingroom/WaitingRoomIT.java) | Order, speed, nobody gets in before the sale opens, live stream |
| [BookingCommandsIT](../../inventory-service/src/test/java/dev/flashseat/inventory/messaging/BookingCommandsIT.java) | Hold, confirm, release through Kafka |
| [ShowCreatedToSeatMapIT](../../inventory-service/src/test/java/dev/flashseat/inventory/messaging/ShowCreatedToSeatMapIT.java) | A new show becomes a seat map. Broken messages don't block anything |
| [SeatStreamIT](../../inventory-service/src/test/java/dev/flashseat/inventory/seat/SeatStreamIT.java) | Live updates arrive, and only for the right show |
| [SeatHoldServiceTest](../../inventory-service/src/test/java/dev/flashseat/inventory/seat/service/SeatHoldServiceTest.java), [SeatMapCacheTest](../../inventory-service/src/test/java/dev/flashseat/inventory/seat/service/SeatMapCacheTest.java) | Both layers of the hold; the cache, also with many visitors |
| [BookingTest](../../booking-service/src/test/java/dev/flashseat/booking/domain/BookingTest.java) | Allowed and forbidden state changes |
| [ResilientBankTest](../../payment-service/src/test/java/dev/flashseat/payment/bank/ResilientBankTest.java) | Retry and circuit breaker |
| [BankApiTest](../../mock-bank/src/test/java/dev/flashseat/mockbank/BankApiTest.java) | The mock bank itself |

Helpers:

| File | What it does |
|---|---|
| `TestcontainersConfiguration.java` in [gateway](../../api-gateway/src/test/java/dev/flashseat/gateway/support/TestcontainersConfiguration.java), [booking](../../booking-service/src/test/java/dev/flashseat/booking/support/TestcontainersConfiguration.java), [catalog](../../event-catalog-service/src/test/java/dev/flashseat/catalog/support/TestcontainersConfiguration.java), [inventory](../../inventory-service/src/test/java/dev/flashseat/inventory/support/TestcontainersConfiguration.java), [payment](../../payment-service/src/test/java/dev/flashseat/payment/support/TestcontainersConfiguration.java), [waiting room](../../waiting-room-service/src/test/java/dev/flashseat/waitingroom/support/TestcontainersConfiguration.java) | Starts the containers that this service needs |
| `TopicProbe.java` in [booking](../../booking-service/src/test/java/dev/flashseat/booking/support/TopicProbe.java), [inventory](../../inventory-service/src/test/java/dev/flashseat/inventory/support/TopicProbe.java), [payment](../../payment-service/src/test/java/dev/flashseat/payment/support/TopicProbe.java) | Reads what the service sent to Kafka |
| [TestShows](../../inventory-service/src/test/java/dev/flashseat/inventory/support/TestShows.java), [KeycloakJwts](../../api-gateway/src/test/java/dev/flashseat/gateway/support/KeycloakJwts.java), [FakeBackend](../../api-gateway/src/test/java/dev/flashseat/gateway/support/FakeBackend.java) | Test data, test tokens, a fake service behind the gateway |

## Can you explain it?

1. How do you prove that no seat is sold twice?
2. What is Testcontainers, and why not H2?
3. A customer says: "My booking hangs." How do you find the reason?

<details><summary>Short answers</summary>

1. Three ways. A test with 500 threads. A database that refuses wrong changes. And after each load test, an audit that compares all databases and the bank.
2. It starts real databases in Docker for the test. H2 behaves differently from Postgres, especially with locks.
3. Look at the booking's history table first. Search the logs for the booking id, open the trace, and see at which service it stopped. Then check the outbox and the dead-letter topics.

</details>
