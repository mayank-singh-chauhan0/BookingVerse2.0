# Stage 5: Waiting room, rate limiting and live updates (SSE)

> **Goal:** survive the opening second of a flash sale. 50,000 people press "Book" at
> 10:00:00. Without protection they all reach booking-service, Postgres and Kafka at
> once, and everything times out for everyone. With this stage:
>
> - a **waiting room** lets them in at a steady rate (say 50 per second),
> - the **gateway** turns away anyone who skips the queue, and throttles anyone who
>   hammers the API,
> - and the seat map updates **live** (Server-Sent Events), so nobody needs to refresh
>   to see which seats just went.

---

## 1. What we built and why

```
                 ┌──────────────── waiting-room-service (8082) ───────────────┐
 show.created ──►│ ShowEventsListener ─► wr:{show}:config  (= "high-demand")   │
 (highDemand)    │                                                            │
 POST /join ────►│ WaitingRoomService ─► ZADD wr:{show}:queue                  │
                 │ AdmissionTicker (every 1 s, every instance, no lock)       │
                 │      └─► admit.lua: ZPOPMIN queue ─► ZADD wr:{show}:admitted│
 GET /stream ◄───│ QueueStreams: {state: WAITING, position: 812, ...}          │
                 │               {state: ADMITTED, admissionToken: "eyJ..."}   │
                 └────────────────────────────────────────────────────────────┘
                                  │ HS256 secret (shared)
                                  ▼
 POST /api/bookings ──► api-gateway: RequestRateLimiter (Redis token bucket, every route)
   X-Admission-Token        └─► booking-create route: CacheRequestBody ─► WaitingRoom filter
                                 high-demand show? valid token, same user, same show? ─► booking-service

 inventory-service: any seat change ─► after commit ─► Redis pub/sub "inventory:seat-changes"
                    ─► every inventory instance ─► its SSE clients on /api/shows/{id}/seats/stream
```

### 1.1 The waiting room, step by step

1. **A queue is opened.** Catalog publishes `show.created`. If `highDemand` is true,
   waiting-room-service writes `wr:{showId}:config` (rate, sale window) and adds the
   show to `wr:shows`. From now on, "is this show high-demand?" means "does that key
   exist?". The gateway asks exactly that.
2. **The user joins.** `POST /api/waiting-room/{showId}/join` puts the user id in the
   sorted set `wr:{showId}:queue`. The score decides the order:
   - **after the sale opens:** the join time (first come, first served);
   - **before it opens:** a random time in the ~11 days before opening. Everyone who
     came early lands in front of everyone who comes later, in random order. This is
     a lottery, like the big ticket sites run. Without it, whoever refreshes fastest
     at 10:00:00.000 (usually a bot) always wins.

   Joining is idempotent (`ZADD NX`): joining again keeps your place.
3. **The turnstile turns.** Every second, every instance runs `AdmissionTicker`, which
   runs `admit.lua` for each open show. The script:
   - reads the time from **Redis** (`TIME`), not from the Java process;
   - computes `elapsed since last-admit × rate` and pops that many users
     (`ZPOPMIN`) into `wr:{showId}:admitted` (score = admitted-at);
   - stores the new `last-admit`.

   It all runs atomically, so with 3 instances ticking at nearly the same moment, the
   first admits 50 and the next two see ~0 ms elapsed and admit nobody. The rate is
   exact for any number of instances, and there's **no ShedLock**: no lock to acquire,
   expire or lose. If every instance pauses for a while, `max-catch-up` (2 s) caps the
   burst when they come back.
4. **The user is let in.** Status (polled or streamed) turns `ADMITTED` and contains an
   **admission token**: a JWT signed with a secret only the waiting room and the gateway
   know (HS256). Claims: `iss=flashseat-waiting-room`, `sub=<user id>`, `showId`,
   `exp = admitted-at + 10 min`, `jti`. Asking again gives a fresh JWT with the **same
   expiry**, so the 10 minutes can't be stretched.
5. **The gateway checks it.** `POST /api/bookings` for a high-demand show without a
   valid token → `403 admission-required` / `admission-invalid`.

### 1.2 Why these choices

| Choice | Why | Alternative we didn't take |
|---|---|---|
| Admission token is a **self-contained JWT** | The gateway checks it with one HMAC computation, no network call. | Store "admitted" in Redis and look it up (one more round trip per booking). |
| **HS256** (shared secret), not RS256 | Only two services, both ours, need it. A symmetric key is simpler (no key pair, no JWKS endpoint). | RS256 + JWKS if third parties had to verify tokens. |
| Token bound to **user and show** | It can't be given to a friend or reused on another show. | — |
| Ticker on **every instance, no lock** | Lua + Redis clock makes it correct without coordination, so there's no single point of failure. | ShedLock: one leader, a failover gap when it dies. |
| SSE status **once per second** | In a busy queue everyone's position changes every second anyway. One small event per user per second is enough for a progress bar. | Push on every change: thousands of events per second per user. |
| Redis keys `wr:{showId}:…` | The `{…}` hash tag keeps one show's keys on one Redis Cluster slot, which a multi-key Lua script requires. | — |

### 1.3 waiting-room-service, file by file

| File | What it does |
|---|---|
| `WaitingRoomApplication` | Boot app with scheduling on; imports common-lib's Kafka retry setup (no outbox/inbox: this service has no database). |
| `config/WaitingRoomProperties` | `flashseat.waiting-room.*`: default rate, admission TTL, shared secret, max catch-up, SSE timeout. |
| `config/SecurityConfig` | Everything needs login; `PUT /{showId}/rate` needs ADMIN. |
| `config/KafkaConfig` | Declares `show.created` (auto topic creation is off in our Kafka). |
| `messaging/ShowEventsListener` | `show.created` → `openQueue` if high-demand. No inbox table: opening a queue twice is harmless (`HSETNX` keeps a rate an admin already changed). |
| `queue/QueueStore` | Every Redis command: open, enqueue (`ZADD NX`), rank (`ZRANK`), admitted-at (`ZSCORE`), run `admit.lua`. All keys expire 1 h after the sale closes, so nothing is left behind. |
| `resources/scripts/admit.lua` | The turnstile (see 1.1 step 3). Also drops admissions older than the TTL. |
| `queue/WaitingRoomService` | The rules: join (idempotent, skips users already admitted), leave, status (position, estimated wait, token), set rate, the pre-sale lottery. |
| `queue/AdmissionTokenIssuer` | Signs the JWT with `NimbusJwtEncoder` + the shared HS256 key. |
| `queue/AdmissionTicker` | `@Scheduled` every second: admits for each active show; forgets shows whose sale has closed; does nothing before opening. |
| `queue/QueueStatus` | The response: `state` (`NOT_REQUIRED`, `NOT_IN_QUEUE`, `WAITING`, `ADMITTED`), position, queue size, estimated wait, token, token expiry. |
| `api/WaitingRoomController` | `POST /join`, `GET /status`, `GET /stream` (SSE), `DELETE` (leave), `PUT /rate`. |
| `api/QueueStreams` | SSE registry: sends the status at once, then every second; completes the stream when `ADMITTED` or `NOT_REQUIRED`. |

`common-lib/waitingroom/WaitingRoomContract` holds what both sides must agree on:
the key names, the header name `X-Admission-Token`, the issuer, the `showId` claim,
and `admissionKey(secret)` (refuses secrets shorter than 32 bytes, the HS256 minimum).

### 1.4 api-gateway, file by file

| File | What it does |
|---|---|
| `pom.xml` | + `spring-boot-starter-data-redis-reactive` (non-blocking Redis for a reactive app). |
| `application.yml` | `default-filters: RequestRateLimiter` (every route). New first route `booking-create` (`POST /api/bookings`) with `CacheRequestBody` + `WaitingRoom`. Redis host, the shared secret, Redis health check off. |
| `config/RateLimitConfig` | `userOrIpKeyResolver`: `user:<sub>` when logged in, `ip:<address>` otherwise. |
| `filter/WaitingRoomGatewayFilterFactory` | The check described in 1.1 step 5. Writes RFC 7807 errors itself (common-lib's handler is servlet-only). |
| `config/SecurityConfig` | CORS exposes `X-RateLimit-Remaining`. |

**Rate limiting.** Spring Cloud Gateway's Redis rate limiter is a token bucket run by
a Lua script: each key has `burstCapacity` (20) tokens, refilled at `replenishRate`
(10) per second, and each request takes one. When the bucket is empty, the answer is
`429 Too Many Requests`. Because the buckets live in Redis, the limit is global across
gateway instances.

**Two failure policies, on purpose:**

| Redis down → | Behaviour | Why |
|---|---|---|
| Rate limiter | **fails open**: requests pass | We lose some protection for a while, but the site stays up. |
| Waiting-room check | **fails closed**: `503` | Letting the crowd skip the queue would cause the exact overload the waiting room exists to prevent. |

And `management.health.redis.enabled: false`: if Redis being down made the gateway
"unhealthy", Kubernetes would restart every gateway pod, and a Redis blip would become
a full outage.

**Why `CacheRequestBody`?** The `showId` is in the JSON body, and a request body is a
stream that can be read only once. `CacheRequestBody` reads it into memory (fine:
booking bodies are tiny), stores it as an exchange attribute, and replays it to
booking-service. The test `aNormalShowNeedsNoAdmissionAndTheBodyReachesTheService`
proves the backend still gets the full body.

### 1.5 inventory-service: the live seat map

| File | What it does |
|---|---|
| `seat/stream/SeatsChanged` | Spring application event: `(showId, seatIds, status)`. `status = null` means "something changed, reload the map". |
| `SeatHoldService`, `SeatBookingService`, `HoldExpirySweeper` | Publish `SeatsChanged` on hold (HELD), confirm (BOOKED), release/expiry/unbook (AVAILABLE). A partial release (some seats were already taken by someone else) sends "reload" instead of guessing. |
| `seat/stream/SeatChangeRelay` | `@TransactionalEventListener(fallbackExecution = true)`: **after commit** (never announce a change that rolls back), `convertAndSend` to Redis channel `inventory:seat-changes`. Also the listener on that channel → `SeatStreams.broadcast`. |
| `config/RedisConfig` | The `RedisMessageListenerContainer` subscribed to that channel. |
| `seat/stream/SeatStreams` | SSE clients per show. Sends `ready` on connect, `seats` events, and a comment line every 20 s so proxies don't close an idle connection. |
| `SeatMapController` | `GET /api/shows/{showId}/seats/stream` (public, like the seat map). |

**Why Redis pub/sub between instances?** The user's SSE connection is on ONE inventory
instance, but the booking may be processed by ANOTHER. Each instance publishes to
Redis, and every instance receives every message and forwards it to its own clients.
Pub/sub is fire-and-forget (a missed message is lost). That's acceptable here because
the client can always re-fetch the snapshot.

**The client recipe** (Stage 6 uses it): open the stream first, wait for `ready`, THEN
load `GET /seats`. Any change made between the two arrives on the stream, so nothing is
missed. (Load first and stream second, and a change in between is lost.)

### 1.6 Retry topics renamed: `<topic>-<service>-retry`

`show.created` now has two consumer groups (inventory and waiting-room). With the old
names (`show.created-retry`), a message that failed in inventory would be retried from a
topic that waiting-room also consumes, and waiting-room would process it a second time.
The retry configuration moved to `common-lib/messaging/KafkaRetryConfiguration` (so
waiting-room can use it without the outbox/inbox beans), and suffixes now include
`spring.application.name`: `show.created-inventory-service-retry`,
`seats.held-booking-service-dlt`, and so on. The old `-retry`/`-dlt` topics in your
local Kafka are now unused; they're harmless (or run `reset`).

### 1.7 Tests (141 in total, all run by `mvn verify`)

| Test | Proves |
|---|---|
| `WaitingRoomIT` (8, Kafka + Redis containers) | `show.created` opens a queue only for high-demand shows; admission happens in order and **at the rate** (2/s → admitted-at times spread ≥ 1.5 s); the token decodes with the shared secret and has the right `sub`, `showId`, issuer, and an expiry that doesn't move; nobody is admitted before the sale opens; joining twice keeps the position, leaving works; the SSE stream ends with `ADMITTED` + token; rate endpoint is ADMIN-only (403/204/404/400); anonymous → 401. |
| `WaitingRoomFilterIT` (11, Redis container + fake booking-service) | Normal show: no token needed and the body arrives intact. High-demand: no token → 403 `admission-required`; valid → forwarded; another user's token, another show's token, an expired token or a forged signature → 403; GETs aren't checked; anonymous → 401 first. |
| `WaitingRoomGatewayFilterFactoryTest` (2) | Redis down → 503 and nothing forwarded; a booking-service error is NOT turned into a 503. |
| `RateLimitIT` (4) | Burst of 3 then 429s; each user has their own bucket; `X-RateLimit-Remaining`; anonymous calls limited per IP. |
| `SeatStreamIT` (2) | A hold, a booking and an unbook are seen live on the stream; another show's changes are not. |
| `SeatHoldServiceTest` (+1) | A partial release asks the map to reload. |

---

## 2. Run it (Windows)

### 2.1 Build and test

```powershell
.\mvnw.cmd clean verify          # 141 tests; Docker Desktop must be running (Testcontainers)
```

### 2.2 Through the queue

```powershell
.\scripts\dev.ps1 app-up         # now also starts waiting-room-service (8082)
.\scripts\dev.ps1 seed           # creates a HIGH-DEMAND show, sale open now; note the show id
```

Window 1, watch the seat map live:
```powershell
.\scripts\dev.ps1 watch-seats <showId>
# event:ready ...
```

Window 2, book:
```powershell
.\scripts\dev.ps1 book <showId>
# 0/4  user1 joins the waiting room...
#      WAITING: position 1 of 1, about 1 s
#      user1 admitted; token valid until ...
# 1/4  user1 books seats A1 and A2...
# ...  Booking ... is CONFIRMED
```
Window 1 now shows `event:seats` lines: `HELD`, then `BOOKED`.

Skip the queue and see the gateway refuse:
```powershell
$t = (Invoke-RestMethod -Method Post http://localhost:8180/realms/flashseat/protocol/openid-connect/token `
      -Body @{grant_type='password';client_id='flashseat-dev';username='user2';password='password'}).access_token
curl.exe -s -X POST http://localhost:8080/api/bookings -H "Authorization: Bearer $t" `
  -H "Content-Type: application/json" -H "Idempotency-Key: $(New-Guid)" `
  -d "{\`"showId\`":\`"<showId>\`",\`"seatIds\`":[]}"
# {"type":"https://flashseat.dev/errors/admission-required","title":"Forbidden","status":403,...}
```

A slow queue, to watch positions move (admin sets 1 user per second):
```powershell
$a = (Invoke-RestMethod -Method Post http://localhost:8180/realms/flashseat/protocol/openid-connect/token `
      -Body @{grant_type='password';client_id='flashseat-dev';username='admin1';password='password'}).access_token
Invoke-RestMethod -Method Put http://localhost:8080/api/waiting-room/<showId>/rate `
  -Headers @{Authorization="Bearer $a"} -ContentType application/json -Body '{"perSecond":1}'
.\scripts\dev.ps1 queue <showId> user2
```

Stream your position (SSE needs the token, so curl rather than a browser tab):
```powershell
curl.exe -N -X POST http://localhost:8080/api/waiting-room/<showId>/join -H "Authorization: Bearer $t"
curl.exe -N http://localhost:8080/api/waiting-room/<showId>/stream -H "Authorization: Bearer $t"
```

### 2.3 Rate limiting

```powershell
.\scripts\dev.ps1 flood          # 60 anonymous requests as fast as possible
# 60 requests in 1.9 s:
#   HTTP 200: 39
#   HTTP 429: 21
```
(The exact split depends on your machine's speed: 20 burst + 10 per elapsed second.)

### 2.4 Look around

- `docker compose -f infra\docker\docker-compose.yml exec redis redis-cli`, then:
  `KEYS wr:*`, `ZRANGE wr:{<showId>}:queue 0 -1 WITHSCORES`, `HGETALL wr:{<showId>}:config`,
  `KEYS request_rate_limiter*`, `SUBSCRIBE inventory:seat-changes` (then book).
- Paste an admission token into https://jwt.io: note `iss`, `showId`, `exp`.
- Kafka UI: the new `...-waiting-room-service-retry/-dlt` topics.

### 2.5 Troubleshooting

| Symptom | Cause / fix |
|---|---|
| `book` says "no waiting room for this show" for the seeded show | waiting-room hadn't consumed `show.created` yet, or isn't running: `.\scripts\dev.ps1 logs waiting-room-service`. (Also see "known gap" below.) |
| 403 `admission-invalid` "belongs to another user" | You queued as one user and booked as another. |
| 403 `admission-invalid` after a while | The token expired (10 min after admission). Join again. |
| Every booking 503 `waiting-room-unavailable` | The gateway can't reach Redis. `.\scripts\dev.ps1 status`. |
| Gateway: `IllegalArgumentException ... at least 32 bytes` on startup | `ADMISSION_TOKEN_SECRET` is too short. |
| Admitted in waiting room, but gateway says invalid signature | The two services have different `ADMISSION_TOKEN_SECRET` values. |
| `curl` shows nothing on a stream | Add `-N` (no buffering). |
| `flood` gets no 429 | Your PowerShell is slower than 10 req/s; run `flood 200`, or lower `FLASHSEAT_RATE_LIMIT_PER_SECOND` in `.env`. |

**Known gap:** a booking sent before waiting-room has consumed `show.created` passes the
gateway (the show isn't "high-demand" yet). In practice the queue is opened when the show
is *created*, days before the sale opens, so this window doesn't matter. Closing it
completely would mean the gateway asking catalog on every booking, which isn't worth it.

---

## 3. Check your understanding (interview questions)

1. **Why does the admission ticker run on every instance without a lock, and how is the
   rate still exact?** *Hint: Redis `TIME`, `last-admit`, atomic Lua, and what a second
   caller sees 5 ms later.*
2. **Why is the admission token a JWT instead of a Redis lookup? Why HS256 rather than
   RS256?** *Hint: a network call on every booking vs. a local HMAC; who needs to verify.*
3. **How do you stop someone giving their admission token to a friend, or using it on a
   different show?** *Hint: `sub` and `showId` checks in the gateway.*
4. **The rate limiter fails open but the waiting-room check fails closed. Defend both.**
5. **Explain the token-bucket algorithm. What do `replenishRate` and `burstCapacity`
   mean, and what does the user see when the bucket is empty?**
6. **Why is the rate limiter keyed by user id and not just IP?** *Hint: offices and
   mobile carriers behind one IP (NAT); a user hopping between IPs.*
7. **Why is the pre-sale queue random but the queue after opening first-come-first-served?**
8. **The gateway needs `showId` from the JSON body. What's the problem with reading a
   request body in a reactive filter, and how does `CacheRequestBody` solve it?**
9. **A user's SSE connection is on inventory instance A, but the booking is confirmed on
   instance B. How does the user see it? What does Redis pub/sub NOT guarantee, and why
   is that acceptable here?** *Hint: stream first, then snapshot.*
10. **Why are retry topics now named `<topic>-<service>-retry`? What went wrong with one
    shared retry topic once two services consumed `show.created`?**

Bonus: *Why publish seat changes `@TransactionalEventListener` after commit instead of
straight away? Why does an SSE connection not cost a thread, and why does the inventory
stream send a comment every 20 s?*

---

## 4. What's next: Stage 6

**Angular frontend:** event list, a seat map that uses the live stream (`ready` → load
snapshot → apply `seats` events), the waiting-room screen with position and estimated
wait, checkout with the hold countdown, and login through Keycloak (Authorization Code
+ PKCE instead of the password grant). Note that the browser's `EventSource` can't send an
`Authorization` header, so the authenticated waiting-room stream will be read with
`fetch()` + a stream reader, while the public seat stream can use plain `EventSource`.
