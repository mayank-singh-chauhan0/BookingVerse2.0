# CLAUDE.md: project context for Claude Code

## Who I am and how we work
- I'm Mayank, a Java/Spring backend developer (Spring Boot, Spring Cloud, microservices, Spring AI) on Windows.
- This project is for my resume. I must be able to explain every line in interviews.
- **Working style:**
  - Build the project **stage by stage** (see the roadmap below). Never jump ahead.
  - For each stage:
    1. Briefly explain what we're building and why.
    2. Write the code.
    3. Write `docs/stages/NN-<name>.md`, covering: what was built and why (file by file), how to run and test it on Windows, troubleshooting, 10 interview questions, and what's next.
  - Comment the code for learning: explain *why*, not just *what*.
  - After each stage, **stop and wait** for me to review and ask questions before starting the next.
  - Run `mvn verify` before saying a stage is done. Fix failures yourself.
- **Everything must stay free of cost.**

## Project: FlashSeat
A distributed, event-driven ticket booking platform for flash sales (thousands of users booking the same seats at once). The main guarantee: **no seat is ever sold twice, and no customer is ever charged twice.**
The full design is in `README.md`. It's the source of truth for architecture, Kafka topics, DB schemas, APIs and folder structure.

## Decisions already made
- **Stack:** Java 25 LTS, Spring Boot 4.1.x, Spring Cloud 2025.1.x, Maven multi-module monorepo. Package root `dev.flashseat`.
- **Spring Boot 4 notes:**
  - Use the renamed starters, e.g. `spring-boot-starter-security-oauth2-resource-server`, `spring-boot-starter-webmvc`.
  - Gateway artifact: `spring-cloud-starter-gateway-server-webflux`. Route properties go under `spring.cloud.gateway.server.webflux.routes`.
  - Jackson 3.
- **Services:**
  - api-gateway (WebFlux, port 8080)
  - event-catalog (8081)
  - waiting-room (8082)
  - inventory (8083)
  - booking, the saga orchestrator (8084)
  - payment (8085)
  - notification (8086)
  - mock-bank (8090)
  - common-lib (shared)
- **Services use Spring MVC + virtual threads** (max. 200 requests in progress per instance; Kafka listeners run on platform threads because of pinning, see Stage 8). Only the gateway is reactive.
- **Auth:** Keycloak (realm `flashseat`, roles USER/ORGANIZER/ADMIN). Test users: user1, user2, organizer1, admin1, all with password `password`. Client `flashseat-dev` is for password-grant testing only.
- **Infra:** Docker Compose in `infra/docker/`.
  - Postgres 16, with one DB per service on one server.
  - Kafka 4.x in KRaft mode: `localhost:9092` from the host, `kafka:29092` inside Docker. Auto topic creation is off.
  - Redis 7, Kafka UI, Mailpit.
  - Observability (profiles `obs` and `app`): Prometheus, Alertmanager, Grafana (:3000), Loki, Alloy, Jaeger (:16686).
  - Our services run under compose profile `app`.
- **Correctness design:**
  - Seat holds: Redis Lua script (atomic, TTL 420s) + DB optimistic locking.
  - Orchestrated saga in booking-service.
  - Transactional outbox (polling relay, `FOR UPDATE SKIP LOCKED`) + idempotent consumers (inbox table).
  - `Idempotency-Key` header on POST /bookings and /payments.
  - Waiting room: Redis sorted set + admission JWT.
  - Money stored as `long` paise.
- **Errors:** RFC 7807 ProblemDetail via `common-lib` (`FlashSeatException` subclasses + `GlobalExceptionHandler`, auto-configured for servlet apps only).
- **Mock payments (mock-bank):**
  - `4111 1111 1111 1111`: unlimited balance, always succeeds (the main card)
  - `4000 0000 0000 0002`: always declined
  - `4000 0000 0000 0119`: 5s delay (timeouts/retries)
  - `4000 0000 0000 0341`: charges but the response is "lost" (refund edge case)
- **Frontend:** minimal Angular app (not React), built near the end.
- **Venues:** cinema halls first.
- **Deployment later:** k3s on Oracle Cloud Always Free (ARM, so build multi-arch images), GitHub Actions, GHCR, SonarCloud, a free subdomain.
- **Windows helper:** `scripts/dev.ps1` (infra-up, app-up, status, logs, build, test, token, whoami, down, reset, seed, book, queue, ui-test, ui-dev, ...) and `scripts/load-test.ps1` (up, users, spike, browse, idempotency, audit). Write any new scripts as PowerShell.
- **Tests:**
  - JUnit 5 + AssertJ
  - Testcontainers for integration tests
  - A concurrency test proving exactly one winner per seat
  - k6 for load tests

## Roadmap and status
| Stage | Content | Status |
|---|---|---|
| 1 | Foundation: parent POM, common-lib, Docker Compose infra, Keycloak realm, gateway with JWT + CORS + correlation ID | ✅ Done and verified end to end: `mvn verify` green (22 tests); infra + Keycloak login chain + gateway in Docker (`app-up`) all working. Maven Wrapper added (Maven 3.9.16). Fixes: CorrelationIdFilter is a WebFilter (401s get the ID); actuator gateway endpoint `access: read-only` (Gateway 5 defaults to off) |
| 2 | Event catalog + inventory: venues/events/shows, Flyway, `show.created` → seat rows, seat map API, Redis Lua holds, 500-thread concurrency test | ✅ Done: `mvn verify` green (58 tests incl. Testcontainers ITs); verified live in Docker via `dev.ps1 seed`. show.created is published AFTER_COMMIT (known dual-write gap, closed by Stage 3 outbox). Also fixed common-lib GlobalExceptionHandler (MVC client errors were 500s) |
| 3 | Booking saga: booking-service, outbox/inbox, hold expiry sweeper (ShedLock), compensation. Also move catalog's show.created onto the outbox | ✅ Done: `mvn clean verify` green (85 tests incl. BookingSagaIT, BookingCommandsIT); verified live in Docker via `dev.ps1 seed` + `book` + `fake-payment` (CONFIRMED and declined→CANCELLED paths, outboxes drained). Added CONFIRMING status and `seats.book-failed` topic; holds idempotent per booking; compensating UPDATE instead of setRollbackOnly; sale window enforced by inventory. Idempotency-Key and CONFIRMED→REFUNDED deferred to Stage 4 |
| 4 | Payment + mock-bank + Resilience4j + refunds + idempotency keys + retry topics/DLT | ✅ Done: `mvn clean verify` green (113 tests incl. PaymentFlowIT with WireMock, BookingSagaIT 20); verified live in Docker with all 4 test cards (one bank charge per booking even for slow/lost-response), cancel CONFIRMED → REFUND_PENDING → REFUNDED, ledger balanced, outboxes drained, Idempotency-Key replay through the gateway. Timeouts/5xx = UNKNOWN → reconciler asks bank by key; Idempotency-Key is Postgres-only (one tx, INSERT ON CONFLICT), not Redis; retry topics `<topic>-retry`/`-dlt`; `seats.release` has `includeBooked` flag; `fake-payment` replaced by `book [card]`, `cancel`, `payment`, `bank` |
| 5 | Waiting room + gateway rate limiting + SSE | ✅ Done: `mvn clean verify` green (141 tests incl. WaitingRoomIT, WaitingRoomFilterIT, RateLimitIT, SeatStreamIT); verified live in Docker: `seed` → `book` through the queue → CONFIRMED, no token / someone else's token → 403, `flood` → 429s, both SSE streams through the gateway. Admission = HS256 JWT (shared `ADMISSION_TOKEN_SECRET`), admit.lua on every instance with Redis TIME (no ShedLock), pre-sale lottery; gateway rate limiter fails open, waiting-room check fails closed (503); seat changes fan out via Redis pub/sub `inventory:seat-changes` after commit; retry topics renamed `<topic>-<service>-retry/-dlt` |
| 6 | Angular frontend | ✅ Done: Angular 22 (standalone, signals, zoneless) in `frontend/`; 19 Vitest unit tests (`dev.ps1 ui-test`, Node runs in Docker; no local Node needed) + `mvn verify` still green (141); verified in headless Chromium (Playwright in Docker) on the real stack: Keycloak PKCE login → waiting room → seat map → hold timer → pay → CONFIRMED, second viewer saw seats turn BOOKED live, reload keeps login, declined card → CANCELLED. keycloak-js directly (not keycloak-angular), tokens in memory + silent check-sso, runtime `config.json`, browser calls gateway directly (CORS), admission token in sessionStorage, plain CSS; served by nginx in compose (`frontend`, port 4200) |
| 7 | Observability: Prometheus, Grafana, OpenTelemetry/Jaeger, Loki, alerts | ✅ Done: `mvn clean verify` green (150 tests incl. OutboxTracingTest with the OTel SDK; BookingSagaIT asserts metrics after commit); verified live in Docker: "pay" = ONE trace of 23 spans across gateway/booking/payment(+bank call)/inventory, all 6 Prometheus targets UP, custom metrics live, JSON logs in Loki linked by traceId, ServiceDown alert → Mailpit FIRING + RESOLVED emails. `spring-boot-starter-opentelemetry` (no agent) + Prometheus pull; `trace_parent` column carries the trace through the outbox; ObservationPredicate: only http server/client + Kafka start traces (gateway attaches parent after creation, so `http.client.requests` must be an entry point); shared `flashseat-observability.yml` via spring.config.import; booking metrics via JPA entity listener counting afterCommit; Alloy (docker.sock) → Loki; Jaeger pinned 2.20.0 (2.21 removed the API Grafana uses); compose profiles `obs`/`app`, `dev.ps1 obs-up`/`obs` |
| 8 | k6 load tests + tuning + documented results | ✅ Done: `mvn clean verify` green (161 tests). k6 in Docker via `scripts/load-test.ps1`, with an audit of all databases + the bank after every sale (always passed: nothing sold or charged twice). Before: 1,000 users → 156-310 confirmed, 652-827 stuck; 2,000 users → nothing sold. After: 1,000 users → 880-898 confirmed, 0 stuck; 2,000 users through the waiting room → 500 seats sold, 0 errors, `POST /bookings` p95 292 ms. Limit: the laptop runs out of Docker memory above ~2,000 users (errors, but data stays correct). Fixes: max. 200 requests in progress (virtual threads had no limit), Kafka listeners on platform threads (pinning deadlock), G1 instead of the silently chosen SerialGC, listener concurrency 6, DB pool 20, outbox relay drains its backlog, 1 s seat map cache, gateway Redis timeout 2 s + DNS cache 5 s, `mem_limit` everywhere. `docker-compose.untuned.yml` brings the old settings back to compare |
| 9 | Helm, k3s on Oracle Free, CI/CD | ⏳ Next |

Update this table when a stage is completed.
