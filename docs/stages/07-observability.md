# Stage 7: Observability (metrics, traces, logs, alerts)

## What we built and why

Up to Stage 6, FlashSeat worked, but when something went wrong you could only `docker logs` one container at a time and guess. In a flash sale you need answers to three questions within seconds:

| Question | Signal | Tool |
|---|---|---|
| **Is something wrong?** (how many, how fast, how often failing) | Metrics | Micrometer → **Prometheus** → Grafana, **Alertmanager** emails |
| **Where is it wrong?** (which hop of a booking is slow or failing) | Traces | Micrometer Tracing + OpenTelemetry → **Jaeger** |
| **Why is it wrong?** (the exact error message) | Logs | JSON logs → **Grafana Alloy** → **Loki** → Grafana |

The three are **linked**: a log line in Grafana has a "Open trace in Jaeger" link (via its `traceId`), and a span in Jaeger has a "Logs" button that shows every log line of that trace, from every service.

Everything is free and runs in Docker: compose profile `obs` (alone) or `app` (with our services).

### The big design decisions

1. **No Java agent.** Spring Boot 4 has `spring-boot-starter-opentelemetry`: the Micrometer **Observation** API (one instrumentation point that produces both a metric AND a span) bridged to the OpenTelemetry SDK. Spring MVC, WebFlux, RestClient, KafkaTemplate, `@KafkaListener`, JDBC and Redis are instrumented by Spring itself. An agent would be one more moving part with bytecode magic you can't explain line by line.
2. **Traces cross the outbox.** Kafka headers carry trace context automatically, but our events don't go straight to Kafka: they wait in the outbox table and a scheduler thread sends them later. We store the W3C `traceparent` in a new `trace_parent` column and the relay continues the trace. Result: **one user action = one trace** in Jaeger. Clicking "pay" gives a single trace of ~23 spans: gateway → booking → outbox → Kafka → payment → the bank call → Kafka → booking → inventory → booking. (Creating the booking and paying are two clicks, so two traces.)
3. **Traces only start at entry points.** Spring observes everything, including the outbox relay polling every 200 ms and the waiting room's ticker. Without a filter Jaeger fills with millions of one-span traces. An `ObservationPredicate` lets a trace start only at an HTTP request (in or out) or a Kafka message/send; anything else is recorded only inside such a trace.
4. **Metrics are pulled (Prometheus), not pushed.** A dead service simply fails its scrape → `up == 0` → the `ServiceDown` alert, for free.
5. **Logs are shipped from outside the apps.** The services just print JSON to stdout. Alloy reads container logs through the Docker socket. Loki being down can never slow a booking.
6. **Business metrics, not just technical ones.** "Bookings confirmed per second", "seat holds turned away by Redis", "payments with unknown outcome", "circuit breaker open": the things a product owner and an on-call engineer actually ask about.

---

## File by file

### common-lib (shared by every service)

| File | What / why |
|---|---|
| `pom.xml` | Optional `micrometer-core`, `micrometer-observation`, `micrometer-tracing` (compile against them; services bring the real ones). Test deps: OTel bridge + `opentelemetry-sdk-testing` for an in-memory span exporter. |
| `outbox/OutboxTracing.java` **(new)** | `currentTraceParent()` turns the current span into a `traceparent` string (`00-<trace id>-<span id>-<flags>`) through the Propagator (the same code that writes HTTP headers). `send(...)` extracts it again and runs the Kafka send inside an **"outbox publish"** span that is a child of the original request. The span ends when Kafka acks, and is tagged with the topic and `outbox.delay.ms` (time the row waited in the table). `disabled()` = NOOP for tests. |
| `outbox/OutboxWriter.java` | INSERT now also writes `trace_parent`. |
| `outbox/OutboxRelay.java` | Selects `created_at, trace_parent` and sends through `OutboxTracing.send`. Inside our span, KafkaTemplate's own observation creates the producer span and writes `traceparent` into the Kafka record headers; the consumer's `@KafkaListener` observation continues from there. |
| `messaging/MessagingConfiguration.java` | Builds `OutboxTracing` from the `Tracer` and `Propagator` beans (NOOP if a service or test has no tracing). Registers the gauge **`flashseat.outbox.pending`**: `SELECT count(*) ... WHERE published_at IS NULL`, evaluated at scrape time. |
| `messaging/KafkaRetryConfiguration.java` | The dead-letter logger also counts **`flashseat.kafka.dead.letters{topic}`**. |
| `autoconfigure/ObservabilityAutoConfiguration.java` **(new)** | Two `ObservationPredicate`s: (1) only `http.server.requests`, `http.client.requests`, `spring.kafka.listener` and `spring.kafka.template` may start a trace, anything else needs a parent observation. Why the client one? Micrometer runs predicates when an observation is CREATED; the reactive gateway attaches the parent only AFTER creating its client observation, so a "needs a parent" rule silently dropped it, and with it the `traceparent` header: every trace stopped at the gateway (found in the live test, see "Lessons" below); (2) `/actuator/**` requests are never observed (one variant for servlet apps, one for the reactive gateway; selected with `@ConditionalOnWebApplication`). Spring ANDs all predicates. Registered in `AutoConfiguration.imports`. |
| `resources/flashseat-observability.yml` **(new)** | Shared settings, imported by each service with `spring.config.import`: sampling probability (1.0 by default), the OTLP endpoint for traces, **OTLP metrics push switched off** (we pull with Prometheus), an `application` tag on every metric, histogram buckets for `http.server.requests` and `flashseat.saga.duration`, and Kafka template/listener observations on. Note: an imported file **overrides** the importing file, so it only holds keys no service sets. |
| Tests | `OutboxTracingTest` (real OTel SDK, in-memory exporter: request span → outbox publish → producer span share one trace id with the right parents; failure marks the span as error; no traceparent → no span). `ObservabilityAutoConfigurationTest` (entry points start traces, parentless background work is dropped, child work is kept, actuator is never observed). |

### Services

| File | What / why |
|---|---|
| 6 × `pom.xml` (gateway, catalog, waiting-room, inventory, booking, payment) | `spring-boot-starter-opentelemetry` + `micrometer-registry-prometheus`. **Not** mock-bank: it plays an outside bank. |
| 6 × `application.yml` | `spring.config.import: classpath:flashseat-observability.yml`; `prometheus` added to the actuator exposure list. |
| 6 × `SecurityConfig.java` | `/actuator/prometheus` is `permitAll` (Prometheus has no token). The services are only reachable inside the Docker network; the gateway is public, so in Stage 9 the Ingress will block `/actuator/**` from the internet. |
| 4 × `V4/V5__outbox_trace_parent.sql` | `ALTER TABLE outbox_event ADD COLUMN trace_parent VARCHAR(64)` in catalog, inventory, booking, payment. Nullable: rows written outside a trace (sweepers) have none. |
| payment `pom.xml` + `bank/BankClient.java` | Adds `spring-boot-starter-restclient` and builds the bank client from Boot's injected `RestClient.Builder` instead of the static `RestClient.builder()`. Only Boot's builder is wired to the ObservationRegistry, so only then does a bank call get a client span and a `traceparent` header. |
| inventory `SeatHoldService.java` | **`flashseat.seat.hold.attempts{result=held / redis_conflict / db_conflict}`**. In a flash sale `redis_conflict` should dwarf everything (layer 1 absorbing the crowd). `db_conflict > 0` means Redis and Postgres disagreed: the safety net worked, but why? Counters are registered in the constructor so every series exists at 0 before the first sale. |
| booking `Booking.java` | A `@Transient` list of status changes not yet counted; `create` and `moveTo` add to it; `takeUncountedTransitions()` hands them over once. The entity knows nothing about Micrometer. |
| booking `metrics/BookingMetrics.java` **(new)** | A JPA entity listener (`@EntityListeners` on Booking; Spring Boot lets Hibernate get it from the Spring context, so constructor injection works). On `@PostPersist`/`@PostUpdate` (after Hibernate wrote the row) it registers a `TransactionSynchronization` and counts in **`afterCommit`**: a rolled-back transition (optimistic lock conflict, Kafka redelivery) is never counted. Metrics: **`flashseat.booking.status{status}`** and **`flashseat.saga.duration{outcome}`** (created → CONFIRMED/FAILED/CANCELLED/EXPIRED, with histogram buckets for p95). Why a listener? Transitions happen in ~10 places (saga, sweeper, REST) and are saved by dirty checking; the listener sees all of them. |
| payment `PaymentService.java` | **`flashseat.payment.outcomes{result=succeeded / failed / unknown}`**, counted after the outcome's transaction committed (the transaction now returns which arm ran). |
| payment `ResilientBank.java` | **`flashseat.bank.circuit.state{state}`**: three gauges, 1 for the current state. Read at scrape time from the breaker itself: nothing to keep in sync. |
| waiting-room `AdmissionTicker.java` | **`flashseat.waiting.room.size{show}`** as a `MultiGauge` (rows replaced each tick, so a finished show disappears) and **`flashseat.waiting.room.admitted{show}`**. The queue size is read once per tick, not on every scrape. |
| Tests | `SeatHoldServiceTest` and `ResilientBankTest` use a `SimpleMeterRegistry` and assert the counters/gauge. `BookingSagaIT` asserts that the CONFIRMED counter and saga timer move **after** a real saga on Kafka + Postgres (proves the after-commit hook fires). |

### infra/docker

| File | What / why |
|---|---|
| `docker-compose.yml` | New services `jaeger` (**pinned to 2.20.0**: 2.21 removed the old `/api/traces` search API that Grafana's Jaeger data source still uses), `prometheus`, `alertmanager`, `loki`, `alloy`, `grafana` with `profiles: ["obs", "app"]`. An `x-observability` YAML anchor gives every Spring service `OTEL_TRACES_ENDPOINT=http://jaeger:4318/v1/traces` and `LOGGING_STRUCTURED_FORMAT_CONSOLE=logstash` (JSON logs only in Docker; the IDE keeps readable logs). |
| `observability/prometheus/prometheus.yml` | Scrape job `flashseat` (6 services, `/actuator/prometheus`, every 15 s) and the Alertmanager address. |
| `observability/prometheus/alerts.yml` | 6 rules: ServiceDown, HighErrorRate (> 1% 5xx), OutboxBacklog (> 500), KafkaConsumerLag (> 1000), BankCircuitOpen, DeadLetters. Each has a `for:` so one blip doesn't page anyone. |
| `observability/alertmanager/alertmanager.yml` | Groups alerts by name and emails them (and their resolution) to Mailpit. |
| `observability/loki/loki.yml` | Single-process Loki, filesystem storage, 72 h retention, structured metadata on. |
| `observability/alloy/config.alloy` | Discover this compose project's containers → label `service` → tail logs → parse JSON → label `level` (5 values) → `traceId` as **structured metadata** (a label per request id would create millions of streams) → Loki. |
| `observability/grafana/provisioning/datasources/datasources.yml` | Prometheus, Loki (derived field `traceId` → Jaeger), Jaeger (traces → logs query in Loki). |
| `observability/grafana/provisioning/dashboards/dashboards.yml` + `dashboards/*.json` | Two dashboards: **FlashSeat - Business** and **FlashSeat - Services** (RED per service, JVM, Kafka lag, WARN/ERROR logs). |

### scripts/dev.ps1
`obs-up` (infra + observability, for services run from the IDE), `obs` (print the URLs); `app-up` now prints them too.

---

## How to run and test it on Windows

```powershell
.\scripts\dev.ps1 test        # mvn clean verify: unit + integration tests
.\scripts\dev.ps1 app-up      # everything, including the observability stack
.\scripts\dev.ps1 seed        # demo show (prints its id)
.\scripts\dev.ps1 book <showId>
```

| What | Where | What you should see |
|---|---|---|
| Dashboards | http://localhost:3000 | Home = **FlashSeat - Business**: bookings confirmed, seat-hold outcomes, funnel. Dashboards → FlashSeat → **Services** for RED/JVM. |
| One action's trace | http://localhost:16686 | Service `api-gateway`, the biggest `http post` trace (the pay click, ~23 spans): gateway → booking-service → `outbox publish` → `payment.requested send` → payment-service `process` → `http post` to the bank → … → `booking.confirmed send`. 4 services, **one** trace. |
| Logs | Grafana → Explore → Loki → `{service="booking-service"}` | JSON lines; expand one → "Open trace in Jaeger". |
| Metrics raw | http://localhost:9090 → query `flashseat_booking_status_total` | One series per status. Status → Targets: 6 targets UP. |
| An alert | `docker stop flashseat-payment-service-1`, wait ~1.5 min | Prometheus → Alerts: ServiceDown pending → firing; an email in Mailpit (http://localhost:8025). `docker start flashseat-payment-service-1` → "RESOLVED" email. |

Running a service from the IDE: `.\scripts\dev.ps1 obs-up`, then start the service. Traces go to `localhost:4318` (Jaeger's published port). Prometheus only scrapes the Docker services, so IDE runs don't show on the dashboards.

---

## Troubleshooting

| Symptom | Cause / fix |
|---|---|
| Jaeger shows no services | The services start before Jaeger is ready, which is fine (the exporter retries). Do a request first; spans are exported in batches every few seconds. Check `OTEL_TRACES_ENDPOINT` in the container: `docker exec flashseat-booking-service-1 env`. |
| A booking is split over several traces | The outbox rows were written before this stage (no `trace_parent`), or a sweeper wrote them (no request = no trace, by design). |
| Prometheus target DOWN with 401 | The service's `SecurityConfig` doesn't permit `/actuator/prometheus`. |
| Target DOWN, "connection refused" | The service isn't running (`dev.ps1 status`), or it is run from the IDE (not scraped). |
| No logs in Loki | `docker logs flashseat-alloy-1`. On Windows the Docker socket path `/var/run/docker.sock` works with Docker Desktop (WSL2 engine). Alloy's UI: `docker exec` is not needed; check the component health in its logs. |
| Logs are plain text, not JSON | `LOGGING_STRUCTURED_FORMAT_CONSOLE` missing: rebuild with `app-up`. |
| No alert email | Prometheus → Alerts shows the state. `pending` = waiting for `for:`. Then Alertmanager (http://localhost:9093) → is it there? Then Mailpit. |
| Grafana dashboard edits are lost | Provisioned dashboards reload from the JSON files: export the dashboard and overwrite the file. |
| Grafana: Jaeger data source "404 Not Found" | Jaeger 2.21+ dropped the legacy query API Grafana searches with. Keep the image at 2.20.0 (see compose). |
| Trace stops at the gateway (booking-service is the root) | The gateway's `http.client.requests` observation was filtered out: it must stay in `ENTRY_POINTS`. |
| Bank call missing from the payment trace | `BankClient` must use Boot's injected `RestClient.Builder`, not `RestClient.builder()`. |
| Grafana logs "can't read ... provisioning/plugins" / Loki "empty ring" at startup | Harmless: optional folders we don't use; Loki's ring warming up. |
| `flashseat_saga_duration` empty | It's only recorded when a saga ENDS (CONFIRMED/CANCELLED/EXPIRED/FAILED). |

---

## Lessons from the live test (worth telling in an interview)

Unit and integration tests were green, but the first look at Jaeger showed every trace **starting at booking-service**: the gateway hop was missing. Reading the gateway's `ObservedRequestHttpHeadersFilter` showed it creates the client observation and only then calls `.parentObservation(...)`, while Micrometer evaluates `ObservationPredicate`s at creation. Our "needs a parent" rule turned it into a no-op, so no `traceparent` header went downstream. Fix: `http.client.requests` is an entry point. The same look showed the bank call missing: the client was built with the static `RestClient.builder()`, which isn't wired to observability. Third: Jaeger 2.21 removed the API Grafana uses, so we pinned 2.20.0. Moral: **observability itself needs an end-to-end check**; green tests don't prove a trace is connected.

---

## 10 interview questions

1. **What's the difference between metrics, traces and logs, and when do you use each?**
   Metrics are cheap aggregated numbers over time: good for dashboards and alerts ("is something wrong, how much?"). Traces follow ONE request across services with timings per hop ("where is it slow/failing?"). Logs are detailed events ("why exactly?"). You go from an alert (metric) to an example trace to that trace's logs. That's why we link them by `traceId`.

2. **How does a trace survive the hop through Kafka, and through your outbox?**
   Spring Kafka's observation writes a W3C `traceparent` header into each record, and the listener's observation reads it. The outbox breaks this: the event is a DB row sent later by a scheduler thread with no active trace. So the writer stores `traceparent` in a `trace_parent` column (in the same transaction), and the relay extracts it and opens an "outbox publish" span as a child of the original request, inside which KafkaTemplate creates the producer span. One booking = one trace.

3. **Why Micrometer Observation / the Boot starter instead of the OpenTelemetry Java agent?**
   One API gives both metrics and spans, Spring instruments its own components, and there's no bytecode instrumentation to debug or explain. It also builds into a normal jar for multi-arch images. The agent would cover more libraries automatically, but we don't need them.

4. **Your services produce spans for everything. How do you stop the noise?**
   An `ObservationPredicate`: only HTTP server/client requests and Kafka listener/producer observations may start a trace (client too, because the reactive gateway attaches its parent after the predicate runs); other observations (Redis calls of the ticker, JDBC of the relay's polling) are kept only when they have a parent. And `/actuator/**` is never observed, so Prometheus scrapes and health checks don't create traces.

5. **Push vs pull metrics: why Prometheus pull?**
   With pull, Prometheus knows the list of targets, so "target didn't answer" is itself a signal (`up == 0`). Services don't need to know where the metrics system is. Push fits short-lived jobs (Pushgateway / OTLP). We even disabled the OTLP metrics pusher that the OpenTelemetry starter brings.

6. **Why histograms for latency instead of the percentiles computed in the app?**
   App-side percentiles can't be combined: the average of two pods' p95 isn't the p95. Histogram buckets are counters, so Prometheus sums them across instances and computes `histogram_quantile(0.95, ...)` correctly. The cost is more series (one per bucket), so we enable it only for HTTP and saga duration.

7. **Why is `traceId` structured metadata in Loki and not a label?**
   Loki indexes labels: every unique label combination is a stream. A label with a new value per request means millions of tiny streams and a dead Loki (high cardinality). Structured metadata is stored with the line, filterable, but not indexed. Same reason our metric tags are low-cardinality (status, result, application); `show` is acceptable because there are few active shows.

8. **How do you make sure a booking status change is counted exactly once?**
   Status changes are recorded on the entity (transient list) and a JPA `@PostUpdate`/`@PostPersist` listener picks them up when Hibernate writes the row. It doesn't count right away: it registers an `afterCommit` callback. If the transaction rolls back (optimistic lock conflict, failed outbox insert), Kafka redelivers and the transition happens again: counting at commit means that retry is the only one counted.

9. **Which alerts did you define and how do you avoid alert fatigue?**
   Symptom-based: service down, >1% 5xx, outbox backlog, consumer lag, bank circuit open, dead letters. Each has a `for:` duration so blips don't page; Alertmanager groups by alert name (10 services down = 1 email per group interval) and repeats only every 4 h. No "CPU > 80%" alerts: that's a cause, not a user-facing symptom.

10. **What would you change for production?**
    Sampling below 1.0 (or tail sampling in an OpenTelemetry Collector that keeps all error/slow traces), Jaeger/Tempo with persistent storage, Prometheus with remote storage or Thanos/Mimir, Alertmanager to Slack/PagerDuty with runbook links, Grafana behind SSO, `/actuator` not reachable from the internet, and exemplars linking metric spikes directly to traces.

---

## What's next: Stage 8

k6 load tests against the real stack: a flash-sale scenario (thousands of virtual users on one show through the waiting room), proving no seat is sold twice under load, and tuning (connection pools, Kafka partitions, virtual threads, Redis). The dashboards built in this stage are how we'll read the results, and the numbers + Grafana screenshots go into `docs/load-test-results/`.
