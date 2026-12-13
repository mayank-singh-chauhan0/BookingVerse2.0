# Stage 8: Load testing and tuning

## What we built and why

Until now we *believed* FlashSeat survives a flash sale. In this stage we simulated one, with thousands of customers fighting for the same seats, and fixed what broke.

Two questions, in this order:

1. **Is it still correct?** No seat sold twice, nobody charged twice. Checked by an **audit** after every sale, which compares three databases and the bank's own records.
2. **Is it fast?** And if not, *why* not, with numbers instead of guesses.

**The short version:** it was correct from the first run to the last, even while services were collapsing. But it was slow, and with 2,000 customers it sold nothing at all. After tuning, the same laptop sells out 500 seats to 2,000 customers with **0 errors**. All numbers: [load-test-results](../load-test-results/README.md).

| 1,000 customers, seats for all | Before | After |
|---|---|---|
| Got tickets | 156-310 | **880-898** (about 900 is the maximum: 10% of cards are declined on purpose) |
| Stuck without an answer | 652-827 | **0** |
| Click to seats held, median | 25-41 s | **2.6-7 s** |

### How we worked

Measure → find the biggest problem → change **that** → measure again. One thing at a time. Two ideas that sounded good were thrown away because the numbers said no: gzip for the seat map (about 30% slower here: it costs CPU, and the network in this test is free), and optimising the hottest method (a profile showed there isn't one).

---

## What we found and fixed

### 1. Virtual threads removed a limit we didn't know we had

**Seen:** 5,000 people joined the waiting room and nobody got an answer. CPU at 100%, all of it garbage collection, then `OutOfMemoryError`.

**Why:** normal Tomcat has 200 threads, so request 201 waits. With virtual threads every request starts at once. Threads are cheap, but a request in progress isn't: about 70 KB of buffers and stack. 2,700 at once filled the 256 MB heap.

**Fix:** `RequestLimitAutoConfiguration`: at most 200 requests in progress per instance, the rest wait in a queue, where they cost little.

### 2. A deadlock: pinned virtual threads

**Seen:** after raising the Kafka listeners from 1 to 6 threads per topic, booking-service started, reported nothing wrong, and answered nobody.

**Why:** the thread dump showed 55 listener threads all waiting for Logback's output lock. They were virtual threads, and the Kafka client logs from inside `synchronized` blocks. On Java 21 a virtual thread that waits there can't let go of the real thread below it (its *carrier*): it's **pinned**. All carriers were pinned, so the one thread whose turn it was had nothing left to run on.

**Fix:** Kafka listeners run on platform threads (`KafkaRetryConfiguration.platformThreadListeners`). They are a few dozen long-lived threads, so virtual threads had no benefit there. Java 24 removes this kind of pinning (JEP 491).

### 3. The wrong garbage collector, chosen silently

**Seen:** a seat map took 18 ms in inventory but 2,174 ms at the gateway. The gateway stood still 17 of every 60 seconds.

**Why:** in a container with less than 1792 MB (or a single CPU) the JVM picks **SerialGC**, which cleans up with one thread while all others wait.

**Fix:** `-XX:+UseG1GC` in every Dockerfile and in compose.

### 4. Everything waited in single file

**Seen:** 19 s from click to hold, while the CPU was not the problem. Bank charges were exactly 50 ms apart.

**Why:** Spring Kafka's default is one thread per `@KafkaListener`, so 20-30 messages a second per topic. And 250 threads were waiting for booking's 10 database connections.

**Fix:** 6 listener threads (= number of partitions; more would be idle), 20 connections per service, and the outbox relay checks every 50 ms instead of 200 ms and keeps going while there is a backlog. **Order is still safe:** events of one booking have the same key, so the same partition, so the same thread.

### 5. Every visitor made Postgres read 500 rows

**Fix:** `SeatMapCache`: the map stays in memory for at most 1 s and is thrown away as soon as a seat changes. p99 at 300 requests/s: 566 → 14 ms.

### 6. A timeout that was too strict

**Seen:** all remaining server errors were 503s from the gateway: "Redis command timed out".

**Why:** Redis answered instantly. The busy gateway needed more than 500 ms to *read* the answer, and then rejected a good booking.

**Fix:** 2 s. Errors went from 52 to 0 in the 2,000-customer sale.

### 7. After a restart, the gateway kept calling the old address

**Seen:** the waiting room was restarted, was healthy, and still every call to it failed.

**Why:** it came back with a new IP. Netty keeps its own DNS cache for as long as the DNS server allows, and Docker's says 10 minutes.

**Fix:** `HttpClientConfig`: believe an address for 5 s at most. Tested by forcing a service onto a new IP: the next call worked.

### 8. The first test froze Docker itself

**Why:** without memory limits, each JVM thinks it owns the whole Docker VM.

**Fix:** a `mem_limit` for every container. (This is also what caused number 3. Fixing one thing can uncover the next.)

---

## File by file

### Load tests

| File | What / why |
|---|---|
| `load-tests/k6/lib/flashseat.js` | Shared helpers: log in, create a show, count server errors, pause with some randomness so that users don't all poll in the same moment. |
| `load-tests/k6/prepare-users.js` | Creates up to 5,000 Keycloak users and logs them in *before* the test. Password hashing is slow on purpose; otherwise we would be testing Keycloak. |
| `load-tests/k6/flash-sale-spike.js` | **The sale.** Each virtual user makes the whole journey once: queue → seat map → book 2 random seats (up to 5 tries) → pay (10% declined) → wait for the result. |
| `load-tests/k6/steady-browse.js` | Only reads, at a fixed rate. |
| `load-tests/k6/idempotency-retry.js` | The same request with the same `Idempotency-Key`, 10 times at once. Must give one booking. |
| `scripts/load-test.ps1` | Runs all of it in Docker, then the audit, then shows the peaks from Prometheus. Exit code 1 if the audit fails. |
| `docs/load-test-results/` | The results, with the raw JSON of each run. |

**What the audit checks** (all must be 0): seats in two confirmed bookings; seats where booking and inventory disagree about the owner; paid without tickets, or tickets without payment; money the bank took that we don't know about; debits minus credits in the ledger; unfinished bookings; unpublished events; seats still on hold.

We also tested the audit: we put one seat into two bookings by hand, and it failed as it should. A check that has never failed proves nothing.

### common-lib

| File | What / why |
|---|---|
| `autoconfigure/RequestLimitAutoConfiguration.java` **(new)** | The limit of 200 requests (finding 1), plus two metrics: `flashseat_http_requests_active` and `_waiting`. |
| `messaging/KafkaRetryConfiguration.java` | Listeners on platform threads (finding 2). Retry and DLT topics get one consumer each; they are normally empty. |
| `outbox/OutboxRelay.java` | After a full batch, takes the next one immediately, for at most 10 s (the lock lasts 30 s). One transaction per batch. |
| Tests | `RequestLimitAutoConfigurationTest`, `KafkaRetryConfigurationTest` (guards against the deadlock coming back), `OutboxRelayDrainTest`. |

### Services

| File | What / why |
|---|---|
| inventory `SeatMapCache.java` **(new)** | One request loads the map, everyone who comes meanwhile waits for that same result. `SeatMapCacheTest` includes the dangerous case: a seat changes *while* the map is loading. |
| inventory `SeatChangeRelay.java` | Throws the cached map away **before** telling the browsers about the change. The other way round, a browser that reloads could get the old map. |
| gateway `HttpClientConfig.java` **(new)**, `application.yml` | DNS cache 5 s; connect timeout 2 s (was 30 s); Redis timeout 2 s. |
| 5 × `application.yml` | Connection pool 20, listener concurrency 6 (booking, inventory, payment); Tomcat `accept-count` 1000 (all 5), because thousands of new connections per second overflowed the default of 100. |

### infra/docker

| File | What / why |
|---|---|
| `docker-compose.yml` | Memory limits, G1, trace sampling as a variable (100% of traces is too much under load), Postgres `max_connections=200`. |
| `docker-compose.untuned.yml` **(new)** | The old settings, so that you can measure "before" again at any time. |

---

## How to run and test it on Windows

```powershell
# 1. Build the jars and start the stack for load testing
#    (1% of traces; Grafana, Loki, Mailpit etc. are stopped to save memory)
.\mvnw.cmd package -DskipTests
.\scripts\load-test.ps1 up

# 2. Create and log in the test users (about 5 minutes the first time; tokens last 4 hours)
.\scripts\load-test.ps1 users -Users 2000

# 3. Warm up, two or three times. Cold JVMs are up to 10 times slower
.\scripts\load-test.ps1 spike -Users 300 -Seats 400 -NoWaitingRoom

# 4. The flash sale, with and without the waiting room
.\scripts\load-test.ps1 spike -Users 2000
.\scripts\load-test.ps1 spike -Users 2000 -NoWaitingRoom

# 5. The other tests
.\scripts\load-test.ps1 browse -Rate 300
.\scripts\load-test.ps1 idempotency

# 6. Compare with the old settings
.\scripts\load-test.ps1 up -Untuned

# 7. Back to normal
.\scripts\dev.ps1 app-up
```

To watch a sale live, start Grafana as well: `docker start flashseat-grafana-1`, then http://localhost:3000.

Close your browser and other big programs first, and don't let the laptop go to sleep during a test. (It happened to us: one "response time" was 16 hours.)

---

## Troubleshooting

| Problem | Cause and fix |
|---|---|
| `thresholds ... have been crossed` | Not a failure of the run: a latency target was missed. What must pass is the **audit**. |
| Audit fails with `unfinishedBookings` and `seatsStillHeld`, the rest is 0 | Customers gave up while their seats were on hold. The holds run out after 7 minutes; run `load-test.ps1 audit -ShowId <id>` again. |
| `Tokens are ... min old` | Run `users` again. |
| First run very slow | Cold JVMs. Warm up first. |
| Everything is slow, even quiet services | The Docker VM is swapping: too many users for the memory. Use fewer, or give Docker more memory. |
| Docker doesn't respond any more | `docker desktop restart`, then fewer users. |
| A service is up but doesn't answer | Take a thread dump. Our image has only a JRE, so borrow a JDK: `docker run --rm --pid container:flashseat-booking-service-1 --user 100:101 eclipse-temurin:21-jdk-alpine jcmd 1 Thread.print` |

---

## 10 interview questions

**1. How do you know that no seat was sold twice under load?**
After each sale an audit compares booking, inventory, payment and the bank's records, seat by seat. It passed for every sale, also for the ones where services were failing. And we proved that the audit can fail, by faking a double sale.

**2. Virtual threads are cheap. Why limit them?**
The thread is cheap, the work isn't. Each request needs memory, a database connection and CPU. The old pool of 200 threads was also a limit that protected us; with virtual threads you have to set that limit yourself.

**3. What is pinning, and how did it hurt you?**
On Java 21, a virtual thread that blocks inside `synchronized` keeps its carrier thread. Our Kafka listeners all waited for the logging lock that way, no carrier was left, and the service froze. A thread dump showed it. The listeners now use platform threads; Java 24 fixes the cause.

**4. Why 6 listener threads and not 50?**
A partition is read by only one consumer of a group, and our topics have 6. More threads would be idle. With 3 instances, each gets 2 partitions per topic.

**5. Does parallel processing break the order of events?**
Not for one booking. Its id is the Kafka key, so its events in a topic go to one partition and are processed one after another.

**6. Why not simply a connection pool of 200?**
All connections compete for the same CPU and disk in Postgres, so beyond some point more connections make it slower. Also, instances × pool size must stay below Postgres's `max_connections`.

**7. How do you keep a cached seat map correct?**
It is removed on every seat change, on every instance (Redis pub/sub), before browsers hear about the change. A 1 s limit covers lost messages. And holding a seat never uses the cache, so an old map can't sell a seat twice.

**8. What is a cache stampede?**
The cached value disappears and a thousand requests load it at the same time. We let the first one load; the others wait for its result (a shared `CompletableFuture`).

**9. Why did you fix the garbage collector in a *gateway*?**
A request took 18 ms in the service and 2 s at the gateway, so the time was lost in between. The GC metrics showed 17 s of pauses per minute. In small containers the JVM silently picks the single-threaded SerialGC.

**10. You planned for 5,000 users. Did you reach it?**
Not on one laptop. 2,000 in 10 seconds work without errors. At 5,000 the machine ran out of memory, because the load generator and 12 containers share 7.6 GB. The data stayed correct, and the services recovered by themselves. The next step is k6 on a second machine and more than one instance per service.

---

## What's next: Stage 9

Helm charts, k3s on Oracle Cloud's free tier, and CI/CD with GitHub Actions. From this stage it takes over: the memory limits, G1, several instances per service (pool size and listener threads are per instance!), gzip at the ingress, and `/actuator/**` blocked from the internet.
