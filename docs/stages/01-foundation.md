# Stage 1: Foundation

**Goal:** set up the skeleton every later stage builds on. That means a multi-module Maven project, a shared library, all infrastructure running in Docker, a login server, and an API gateway that only lets in users with a valid token.

When this stage works, you can log in as `user1` and the gateway will tell you who you are and what roles you have. No booking logic yet. That starts in Stage 2.

---

## 1. What we built and why

```
BookingPlatform/
├── pom.xml                      ← parent POM: versions for everything, list of modules
├── mvnw / mvnw.cmd / .mvn/      ← Maven Wrapper: builds with a pinned Maven (3.9.16), no install needed
├── .gitignore / .gitattributes  ← keep secrets and build output out of Git; fix Windows line endings
├── .env.example                 ← template for local passwords (copy to .env if you want to change them)
├── common-lib/                  ← code shared by all services
│   └── src/main/java/dev/flashseat/common/
│       ├── security/KeycloakRealmRoleConverter.java
│       ├── error/               ← FlashSeatException + subclasses + GlobalExceptionHandler
│       └── autoconfigure/CommonWebAutoConfiguration.java
├── api-gateway/                 ← the single entry point for all traffic
│   ├── Dockerfile
│   └── src/main/java/dev/flashseat/gateway/
│       ├── GatewayApplication.java
│       ├── config/SecurityConfig.java, CorsProperties.java
│       ├── filter/CorrelationIdFilter.java
│       └── web/WhoAmIController.java
│   └── src/test/java/dev/flashseat/gateway/
│       ├── GatewaySecurityIntegrationTest.java  ← boots the real gateway, checks auth/CORS/correlation ID
│       └── filter/CorrelationIdFilterTest.java
├── infra/docker/
│   ├── docker-compose.yml       ← Postgres, Kafka, Redis, Keycloak, Kafka UI, Mailpit (+ our services)
│   ├── postgres/init.sql        ← creates one database per service
│   └── keycloak/flashseat-realm.json  ← realm, roles, clients, test users
├── scripts/dev.ps1              ← Windows helper: start, stop, build, test, get tokens
└── docs/stages/01-foundation.md ← this file
```

### 1.1 Parent POM (`pom.xml`)

A **multi-module Maven project**: one parent POM, many child modules.

- `spring-boot-starter-parent 4.1.2` sets sensible defaults (Java version, plugin versions, dependency versions for everything in the Spring Boot ecosystem).
- The `spring-cloud-dependencies` BOM (`2025.1.4`) sets versions for Spring Cloud projects such as Gateway. A **BOM** ("bill of materials") is a list of tested-together versions. You import it once, then declare dependencies **without** version numbers.
- `<modules>` lists the modules. We add one service per stage.

**Why a monorepo?** One developer, shared code, and one `mvn verify` builds and tests everything. In a large company each service might have its own repo, but the trade-off favours a monorepo here (see the README's design decisions table).

### 1.2 `common-lib`

Code every service needs, written once.

**`KeycloakRealmRoleConverter`**: Keycloak puts roles inside the token like this:

```json
"realm_access": { "roles": ["USER", "ORGANIZER", "default-roles-flashseat"] }
```

Spring Security doesn't understand that shape. The converter turns each role into `ROLE_USER`, `ROLE_ORGANIZER` and so on, so `hasRole("ADMIN")` works. It has no web dependency, so both the reactive gateway and the servlet services can use it.

> You'll also see `ROLE_DEFAULT-ROLES-FLASHSEAT` in your roles. That's Keycloak's "default role" container (every new sign-up gets it, and it includes `USER`). It's harmless, and we never check for it.

**Error handling (`error/` package)**: every service returns errors in the same **RFC 7807 Problem Details** format:

```json
{
  "type": "https://flashseat.dev/errors/seats-unavailable",
  "title": "Seats unavailable",
  "status": 409,
  "detail": "Seat A-12 is held",
  "instance": "/api/bookings"
}
```

- `FlashSeatException` is the base class. Each subclass knows its HTTP status and a stable `type` slug.
  - `ResourceNotFoundException` → 404
  - `ConflictException` → 409
  - `BusinessRuleException` → 422
- `GlobalExceptionHandler` (`@RestControllerAdvice`) catches them and builds the response. Unknown exceptions become a generic 500 **without** leaking stack traces or SQL. The details go to the server log only.

**Why a standard error format?** The frontend (and any client) handles errors with one piece of code. The `type` slug is for code to switch on, and `detail` is for humans.

**`CommonWebAutoConfiguration`**: how `GlobalExceptionHandler` gets into each service automatically.

1. Spring Boot reads `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports` from every jar at startup.
2. Our file lists `CommonWebAutoConfiguration`.
3. That class is `@ConditionalOnWebApplication(type = SERVLET)`, so it loads in Spring MVC services but **not** in the reactive gateway.

This is the same mechanism Spring Boot's own starters use. A service just adds the dependency, and it works.

### 1.3 API gateway

Built with **Spring Cloud Gateway (WebFlux)**, a reactive, non-blocking server running on Netty.

**Why reactive for the gateway?** A gateway mostly *waits*: for the downstream service, for the network. A blocking server needs one thread per waiting request, while a non-blocking one handles thousands of waiting requests on a few threads. During a flash sale, that difference is what keeps the front door open. (Our services will use normal Spring MVC + virtual threads, which is simpler to write and debug.)

**Routes** (`application.yml`): "path X goes to service Y".

| Path | Goes to |
|---|---|
| `/api/events/**`, `/api/venues/**` | event-catalog-service (8081) |
| `/api/shows/*/seats/**` | inventory-service (8083) |
| `/api/waiting-room/**` | waiting-room-service (8082) |
| `/api/bookings/**` | booking-service (8084) |
| `/api/payments/**` | payment-service (8085) |

Those services don't exist yet, so calling these paths now returns a 5xx error. That's expected.

**`SecurityConfig`**: the gateway is an **OAuth2 resource server**.

- It doesn't log anyone in. **Keycloak** does that and issues a signed JWT.
- On every request, the gateway checks the token's **signature** (with Keycloak's public keys), **expiry** and **issuer**.
- Access rules:
  - Health endpoints and CORS pre-flight → public
  - `GET /api/events/**` and seat maps → public (anyone can browse)
  - `/api/venues/**` and `/actuator/**` → `ADMIN` only
  - Everything else → any logged-in user
- CSRF is disabled because there are no cookies. Tokens travel in the `Authorization` header, and CSRF attacks rely on browsers sending cookies automatically.
- CORS allows the Angular app at `http://localhost:4200` to call the API from the browser.

**`CorrelationIdFilter`**: gives every request an `X-Correlation-Id` header (it reuses a valid one from the client, otherwise generates a UUID). The ID is passed to downstream services and returned to the client. Later, every log line will include it, so you can follow one request across all services. The filter rejects weird client IDs (for example `<script>`), so nobody can inject junk into your logs.

It's a plain WebFlux `WebFilter`, **not** a Gateway `GlobalFilter`, and that choice matters. A `GlobalFilter` only runs for requests that matched a route and are about to be proxied. Spring Security runs *before* routing, so a request rejected with 401/403 never reaches a `GlobalFilter` and the client would get no ID, on exactly the responses users complain about. (The first version of this code made that mistake; the first real run caught it.) As a `WebFilter` ordered `HIGHEST_PRECEDENCE`, it runs before Spring Security's filter chain (order -100), so every response has the header, including 401s, 403s, health checks and errors. The gateway forwards the *mutated* request's headers, so downstream services still receive the ID.

**`GatewaySecurityIntegrationTest`**: starts the whole gateway on a random port (`@SpringBootTest(webEnvironment = RANDOM_PORT)`) and calls it over HTTP with `WebTestClient`. Unit tests check one class at a time, but most gateway bugs are *wiring* bugs: a misspelled property, filters in the wrong order, one security rule shadowing another. This test checks: health is public; no token or a garbage token → 401; `/actuator/gateway` isn't public; CORS allows `localhost:4200` and rejects other origins; rejected requests still carry a correlation ID. It needs no Keycloak, because Spring only downloads Keycloak's signing keys the first time it has to verify a well-formed token.

**`GatewayAuthenticatedAccessTest`**: the partner test for requests *with* a valid token. It replaces the one bean that talks to Keycloak, the `ReactiveJwtDecoder`, with a Mockito stub (`@MockitoBean`) that turns `"user-token"` / `"admin-token"` into Jwt objects shaped like Keycloak's. Everything after decoding is real: the role converter, the security rules, the controllers and actuator. It checks that `/api/gateway/me` maps roles, that a USER gets 403 on admin endpoints, that an ADMIN can list routes, and that even an ADMIN can't *change* routes. It's a separate class because `@MockitoBean` changes the Spring context, and the other test should keep the real decoder.

**Actuator `gateway` endpoint (`application.yml`)**: Spring Cloud Gateway 5 ships this endpoint switched off (`access: none`). Listing it in `exposure.include` alone gives a **404**, which the first live run with Keycloak revealed. We set `management.endpoint.gateway.access: read-only`: admins can `GET /actuator/gateway/routes`, but the `POST`/`DELETE` operations that create, delete or refresh routes at runtime stay disabled. A writable gateway endpoint would let one stolen admin token re-route all traffic to an attacker's server.

**Maven Wrapper (`mvnw.cmd`, `.mvn/wrapper/`)**: a tiny script that downloads the exact Maven version written in `maven-wrapper.properties` (3.9.16) on first use and caches it in `%USERPROFILE%\.m2\wrapper`. Everyone (you, CI, a reviewer cloning the repo) builds with the same Maven, and nobody has to install it. Commit these files.

**`WhoAmIController`**: `GET /api/gateway/me` returns your username, roles and token expiry. It's a debugging endpoint that proves the whole login chain works before any real service exists.

**`Dockerfile`**: a two-stage build. Stage 1 splits the jar into layers (libraries vs. your code). Stage 2 copies the layers into a small JRE image and runs as a **non-root** user. Libraries rarely change, so Docker reuses that layer from cache, and rebuilds after a code change are fast.

### 1.4 Infrastructure (`infra/docker/docker-compose.yml`)

| Container | What it's for | Used from stage |
|---|---|---|
| `postgres` | One server with `catalog_db`, `inventory_db`, `booking_db`, `payment_db`, `notification_db`, `keycloak_db` | 1 (Keycloak), 2 (services) |
| `kafka` | Event backbone, single broker, KRaft mode (no ZooKeeper) | 2–3 |
| `redis` | Seat holds, waiting room, rate limiting, idempotency | 2 |
| `keycloak` | Login server, issues JWTs | 1 |
| `kafka-ui` | Browse topics and messages in the browser | 2 |
| `mailpit` | Fake email inbox | 4 |
| `api-gateway` | Our gateway, only with `--profile app` | 1 |

Things worth understanding:

- **Database-per-service:** each service owns its database and never touches another's tables. Locally they share one Postgres *server* to save RAM, but they're separate *databases*.
- **Kafka's two listeners:** apps inside Docker connect to `kafka:29092`, and apps on your PC (running from IntelliJ) connect to `localhost:9092`. One address can't work for both, because `kafka` means nothing to your PC and `localhost` means the container itself inside Docker.
- **Auto topic creation is off:** a typo in a topic name fails loudly instead of silently creating a new topic.
- **The Keycloak issuer trick:** a token says who issued it (`iss`). The gateway rejects tokens whose `iss` doesn't match its config. Your PC calls Keycloak at `localhost:8180`, but a gateway inside Docker must call it at `keycloak:8080`. Fix:
  - `KC_HOSTNAME=http://localhost:8180` makes Keycloak always write `iss = http://localhost:8180/realms/flashseat`.
  - The gateway checks the issuer against `localhost:8180` but downloads signing keys from `keycloak:8080` (`jwk-set-uri`).
- **Health checks** let containers wait for their dependencies (Keycloak waits for Postgres to be healthy).

### 1.5 Keycloak realm (`flashseat-realm.json`)

Imported on first start.

- **Realm** `flashseat`: an isolated space for our users.
- **Roles:** `USER`, `ORGANIZER`, `ADMIN`.
- **Clients:**
  - `flashseat-frontend`: for the Angular app. Public client using Authorization Code + **PKCE** (browsers can't keep secrets, and PKCE protects the login redirect).
  - `flashseat-dev`: **local testing only.** Allows "username + password → token" requests (the password grant) for scripts, Postman and k6. Never enable this in production.
- **Test users** (password for all: `password`):

| Username | Roles |
|---|---|
| `user1`, `user2` | USER |
| `organizer1` | USER, ORGANIZER |
| `admin1` | USER, ORGANIZER, ADMIN |

---

## 2. Run it (Windows)

### 2.1 One-time setup

1. **Install:**
   - JDK 21 or newer (e.g. Eclipse Temurin 21 or 25). The POM compiles with `--release 21`, so a newer JDK still produces Java 21 bytecode.
   - No Maven install needed: the project ships the Maven Wrapper (`mvnw.cmd`)
   - Docker Desktop with the WSL2 backend
   - Git
   - PowerShell 7 (`winget install Microsoft.PowerShell`, then use `pwsh` instead of the old Windows PowerShell). Some test commands below need it.
2. **Allow PowerShell scripts** (once):
   ```powershell
   Set-ExecutionPolicy -Scope CurrentUser RemoteSigned
   ```
3. **Initialise Git:**
   ```powershell
   git init
   git add .
   git commit -m "Stage 1: foundation - parent POM, common-lib, gateway, infra"
   ```

> ⚠️ **OneDrive warning:** your project lives inside OneDrive. OneDrive tries to sync every file Maven writes to `target/` (and later `node_modules/`). This slows builds and can cause "file is locked" errors. If you hit problems, either move the project to something like `C:\dev\BookingPlatform`, or pause OneDrive while working. Your code is safe on GitHub anyway.

### 2.2 Build and test

```powershell
.\scripts\dev.ps1 test
```

Or directly: `.\mvnw.cmd verify`

Expected: `BUILD SUCCESS`, with 22 tests passing (7 in common-lib, 15 in api-gateway).

Harmless log noise you'll see:
- `ERROR ... Unhandled exception ... SQL syntax error near 'show_seat'`: a test throws this **on purpose** to prove internal details never reach the client.
- `HV000271: Using @Valid on a container ... is deprecated`: comes from Spring Cloud Gateway's own classes, not our code.
- `Mockito is currently self-attaching`: a JDK 21+ notice from the test tooling. Tests still run.

### 2.3 Start the infrastructure

```powershell
.\scripts\dev.ps1 infra-up
.\scripts\dev.ps1 status
```

Wait until `postgres`, `kafka`, `redis` and `keycloak` show **healthy**. Keycloak takes 30–60 seconds the first time.

Check in the browser:
- http://localhost:8180: Keycloak. Log in as `admin` / `admin`, switch to the **flashseat** realm (top-left dropdown), and look at Users, Realm roles and Clients.
- http://localhost:8089: Kafka UI (no topics yet).
- http://localhost:8025: Mailpit (empty inbox).

### 2.4 Run the gateway

**Option A: from IntelliJ (best while developing).** Open the `BookingPlatform` folder in IntelliJ as a Maven project. Run `GatewayApplication`.

**Option B: in Docker.**
```powershell
.\scripts\dev.ps1 app-up
```

### 2.5 Test the login chain

```powershell
# No token → 401 Unauthorized
Invoke-WebRequest http://localhost:8080/api/gateway/me -SkipHttpErrorCheck | Select-Object StatusCode

# With user1's token → your identity
.\scripts\dev.ps1 whoami user1
```

Expected output:

```json
{
  "username": "user1",
  "userId": "3f6c...-uuid",
  "email": "user1@flashseat.dev",
  "roles": ["FACTOR_BEARER", "ROLE_USER"],
  "tokenExpiresAt": "2026-12-09T15:30:00Z"
}
```

`ROLE_USER` comes from our `KeycloakRealmRoleConverter`. `FACTOR_BEARER` is added by **Spring Security 7** itself: it now records *how* you authenticated (here, a bearer token) as an authority. That makes rules like "this endpoint needs password AND one-time code" possible. It's expected, and harmless for us.

Then try the role checks:

```powershell
# user1 is not an admin → 403 Forbidden
$t = (Invoke-RestMethod -Method Post -Uri http://localhost:8180/realms/flashseat/protocol/openid-connect/token `
      -Body @{grant_type='password'; client_id='flashseat-dev'; username='user1'; password='password'}).access_token
Invoke-WebRequest http://localhost:8080/actuator/gateway/routes -Headers @{Authorization="Bearer $t"} -SkipHttpErrorCheck | Select-Object StatusCode

# admin1 → 200, with a list of all routes
.\scripts\dev.ps1 token admin1    # token is now in your clipboard
```

Also:
- Paste a token into https://jwt.io and find `iss`, `exp`, `preferred_username` and `realm_access.roles`.
- Look at any response's headers for `X-Correlation-Id`.

### 2.6 Troubleshooting

| Symptom | Likely cause | Fix |
|---|---|---|
| `401` even with a token | Token expired (15 min), or issuer mismatch | Get a new token. Set `logging.level.org.springframework.security: DEBUG` in the gateway and read the reason. |
| Keycloak stays "unhealthy" | Still importing on first start, or Postgres not ready | `.\scripts\dev.ps1 logs keycloak` |
| Token request fails with "Account is not fully set up" | User is missing email or name | Use the provided test users, or fill in the profile in the admin console |
| Changes to `flashseat-realm.json` don't apply | The realm is only imported when it doesn't exist yet | `.\scripts\dev.ps1 reset` (deletes local data), then `infra-up` |
| Port already in use | Another program (often a local Postgres on 5432) | Stop it, or change the left-hand port in `docker-compose.yml` |
| `mvn` not found | Maven isn't on PATH | You don't need it: use `.\mvnw.cmd` (or `.\scripts\dev.ps1 build`) |
| `mvnw.cmd` fails with "JAVA_HOME not set" / wrong Java | The wrapper can't find a JDK | Make sure `java -version` works in the same terminal, or set `JAVA_HOME` to your JDK folder |
| `/actuator/gateway/routes` gives 404 for admin1 | Gateway 5 disables that endpoint by default | Check `management.endpoint.gateway.access: read-only` is in `application.yml` |
| `-SkipHttpErrorCheck` "parameter cannot be found" | You're in Windows PowerShell 5.1 | Use PowerShell 7 (`pwsh`) for those commands |
| `/api/events` returns 500 | The catalog service doesn't exist yet (Stage 2) | Expected for now; any route to a not-yet-built service fails |

---

## 3. Check your understanding (interview questions)

Try to answer these out loud before moving on.

1. Why does the gateway validate the JWT itself, instead of calling Keycloak on every request? *(Hint: signatures, public keys, latency, Keycloak as a bottleneck.)*
2. If the gateway validates tokens, why will each service validate them **again**? *(Defence in depth: what if someone reaches a service directly inside the cluster?)*
3. What's the difference between authentication and authorization? Where does each happen here?
4. Why is CSRF protection disabled, and when would that be a mistake?
5. What is a BOM, and why don't child POMs specify versions?
6. How does `GlobalExceptionHandler` end up in a service without any `@Import` or component scan? Why doesn't it load in the gateway?
7. Why does Kafka need two listeners in Docker Compose?
8. Why is the gateway reactive but the services will be Spring MVC?
9. What's the risk of the `flashseat-dev` client (password grant) in production?
10. What is PKCE and why does a browser app need it?

---

## 4. What's next: Stage 2

**Event catalog + inventory:**
- Venues, seat layouts, events and shows in `catalog_db`, with Flyway migrations.
- When a show is created, the catalog publishes `show.created` to Kafka. The inventory service consumes it and creates one `show_seat` row per seat.
- The seat map API.
- **The Redis Lua script that holds seats atomically**, plus the test where 500 threads fight for one seat and exactly one wins.
