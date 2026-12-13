# Stage 6: Angular frontend

> **Goal:** a small but real customer app on top of everything built so far: browse
> events, join the waiting room, pick seats on a live seat map, pay with a test card
> while a hold timer counts down, and see or cancel your bookings. It's deliberately
> minimal (no component library). The interesting parts are how it talks to a
> distributed, asynchronous backend: PKCE login, two kinds of SSE, idempotency keys,
> and polling a saga.

---

## 1. What we built and why

```
 Browser (http://localhost:4200, served by nginx)
 ├─ /                                  events list            GET /api/events            (public)
 ├─ /events/:eventId                   event + shows          GET /api/events/{id}       (public)
 ├─ /events/:e/shows/:s/queue  [login] waiting room           POST /join, GET /stream    (fetch SSE + Bearer)
 ├─ /events/:e/shows/:s                seat map (SVG)         GET /seats/stream (EventSource) → GET /seats
 │                                     Book                   POST /api/bookings  + Idempotency-Key + X-Admission-Token
 ├─ /bookings/:id              [login] checkout               GET /api/bookings/{id} every 1.5 s, POST /pay, /cancel
 └─ /my-bookings               [login] my bookings            GET /api/bookings/me

 Login: browser ⇄ Keycloak (localhost:8180), Authorization Code + PKCE, client "flashseat-frontend"
 Every API call goes to the gateway (localhost:8080) directly; CORS already allows :4200.
```

### 1.1 Key decisions

| Decision | Why | Alternative |
|---|---|---|
| **Angular 22, standalone components + signals, zoneless** | The current Angular way: no NgModules, no zone.js. Signals say exactly what changed, so Angular re-renders only that. | NgModules + zone.js (legacy). |
| **keycloak-js directly** (≈90 lines in `auth.service.ts`) | Keycloak's own library, versioned with Keycloak (26.x). Nothing in between that has to match Angular's version, and every line is ours to explain. | keycloak-angular (one more dependency, same thing underneath). |
| **Authorization Code + PKCE**, public client | A browser can't keep a client secret. PKCE makes a stolen authorization code useless without the verifier that never left the tab. | Implicit flow (deprecated, token in the URL). Password grant (the app would see the password). |
| **Tokens in memory**, re-obtained by silent check-sso | Nothing for a malicious script to read from localStorage. A reload still keeps you logged in (Keycloak session cookie + hidden iframe). | localStorage (simple, but readable by any script on the page). |
| **Runtime `config.json`** instead of `environment.ts` | One image for every environment: Stage 9 swaps the file (ConfigMap) instead of rebuilding. | Build-time environments (one build per environment). |
| **Call the gateway directly** (CORS) | The gateway already has CORS for :4200 (Stage 1). The rate limiter keys anonymous users by IP; behind an nginx proxy every user would share nginx's IP. | nginx proxies `/api` (same origin, no CORS; needs X-Forwarded-For handling first). |
| **Plain CSS, no UI library** | "Minimal app": less to load, nothing extra to explain. | Angular Material / Tailwind. |
| **Node runs in Docker** (`ui-test`, `ui-dev`, Dockerfile) | Nothing to install on Windows; the same Node version everywhere. `node_modules` lives in a Docker volume, not in OneDrive. | Install Node locally (also works: `npm install`, `npm start`). |

### 1.2 core/: the plumbing, file by file

| File | What it does and why |
|---|---|
| `config.ts` | `AppConfig` (gateway URL, Keycloak URL/realm/client) + the `APP_CONFIG` injection token. |
| `main.ts` (src/) | Fetches `/config.json` first, then starts Angular with it. |
| `app.config.ts` | Providers: router with **component input binding** (route params become `input()`s), HttpClient with `withFetch()` and the auth interceptor, and an **app initializer** that asks Keycloak "already logged in?" before the first page renders. |
| `auth.service.ts` | Wraps keycloak-js: `init` (check-sso, PKCE S256, never throws, so the app still works anonymously if Keycloak is down), `login(returnTo)`, `logout` (also clears admission tokens), `token()` (refreshes if it expires within 30 s), and the signals `loggedIn`, `userId`, `username`. |
| `auth.interceptor.ts` | Adds `Authorization: Bearer …` **only to our gateway's URLs** (never leak a token to another host), and only when logged in. |
| `auth.guard.ts` | Login-only pages: if logged out, go to Keycloak and come back to the same URL. UX only; the backend checks every call anyway. |
| `api.ts` | Every backend call in one typed service. Idempotency keys and the admission token are parameters: the caller knows what "the same action" is. |
| `models.ts` | TypeScript mirrors of the Java records. Money stays integer paise. |
| `problem.ts` | RFC 7807 → user text (`detail`), plus `problemType()` (`admission-required`…) for code to branch on. Own words for bodiless errors (status 0, 429). |
| `sse.ts` | `eventSource()` for public streams (auto-reconnect), `fetchEventStream()` for authenticated ones (fetch can send headers), and `SseParser` for the wire format (chunks can split lines). |
| `idempotency.ts` | `ActionKey`: one UUID per user action, reused by retries and reset when the action ends or changes. |
| `admission.store.ts` | The waiting-room token per show in **sessionStorage** (it must survive the login redirect; it should die with the tab), dropped 5 s before it expires. |
| `shared/paise.pipe.ts` | `25000 → ₹250.00`, only at display time. |

### 1.3 features/: the pages

**Events** (`events/event-list.page.ts`, `event-detail.page.ts`). A list with category
filters, then the event's shows with venue, sale window and prices. A high-demand show
gets a "waiting room" badge, and its button goes to the queue instead of the seats.

**Waiting room** (`waiting-room/waiting-room.page.ts`). Joins the queue (idempotent, so a
reload keeps your place), then follows `GET /stream` with `fetchEventStream`. The stream
needs the Bearer token, and `EventSource` can't send headers. It shows your position, a
progress bar (relative to where you started), the estimated wait, and before the sale
opens, an explanation of the random pre-sale order. On `ADMITTED` it saves the token and
goes to the seat map with `replaceUrl` (so "Back" doesn't return to the queue). If the
connection drops, `retry({ delay: 2000 })` reconnects. Nothing is lost, because the place
in line lives in Redis.

**Seat map** (`seat-map/seat-map.page.ts`, `live-seats.ts`).
- **Drawing.** An SVG built from each seat's grid position (x = column, y = row), with
  rows labelled A, B, C and colours per section. Held/booked seats are orange/grey;
  selected seats are indigo.
- **Live updates.** `LiveSeats` implements the Stage 5 recipe: **stream first** (`ready`)
  → **then snapshot** → apply each `seats` change. If a change arrives *while* the
  snapshot is loading, it reloads once more instead of guessing which is newer (the change
  might already be in the snapshot, and applying it blindly could undo a newer state). A
  `status: null` change also means reload. Every reconnect sends `ready` again, so the map
  re-syncs after a network drop.
- **Seat taken mid-selection.** An `effect()` removes a selected seat that someone else
  just took and tells the user ("Just taken by someone else: A3").
- **Booking.** `POST /api/bookings` with an `ActionKey` (same key if the user clicks again
  after a network error, a new key once the seats change) and, for high-demand shows, the
  admission token. A `403 admission-*` clears the stored token and the banner offers the
  queue again.

**Checkout** (`checkout/checkout.page.ts`).
- **Polling.** The booking API is asynchronous (202), so the page polls
  `GET /bookings/{id}` every 1.5 s until the status settles (CONFIRMED, REFUNDED, FAILED,
  CANCELLED, EXPIRED). It shows a human sentence per saga state.
- **Hold timer.** While SEATS_HELD, it shows the hold countdown (from `holdExpiresAt`, a
  1 s signal tick) and a card select with the four mock-bank test cards.
- **Pay.** `POST /pay` with its own `ActionKey`, so a double click can't charge twice
  (and the backend would replay anyway).
- **Cancel.** Before payment it releases the seats; after CONFIRMED it refunds. Polling
  restarts to follow REFUND_PENDING → REFUNDED.
- **Seat labels.** The booking only has seat ids, so the labels ("Silver A3") come from
  the seat map.

**My bookings** (`my-bookings/my-bookings.page.ts`). `GET /api/bookings/me`, with a status
badge and a link to each booking.

**Shell** (`app.ts`, `app.routes.ts`). Header with Events / My bookings and Log in / Log out.
Every page is **lazy-loaded**, so the first download is 84 kB gzipped and each page loads
1–4 kB more when opened.

### 1.4 Docker and scripts

| File | What it does |
|---|---|
| `frontend/Dockerfile` | Stage 1 `node:24-alpine`: `npm ci` (cached layer) + `ng build`. Stage 2 `nginx:1.29-alpine` serves the static files. Both bases are multi-arch (ARM for Stage 9). |
| `frontend/nginx.conf` | SPA fallback (`try_files … /index.html`, so a reload on `/events/x` works); hashed JS/CSS cached for a year; `index.html` and `config.json` never cached. |
| `docker-compose.yml` | New `frontend` service (profile `app`), port **4200**: the origin Keycloak's client and the gateway's CORS already allow. |
| `scripts/dev.ps1` | `ui-test` (Vitest + production build) and `ui-dev` (dev server with live reload, polling because file events don't cross into the container). |

### 1.5 Tests

**19 unit tests (Vitest, jsdom), run by `dev.ps1 ui-test`:**

| Test | Proves |
|---|---|
| `sse.spec.ts` (4) | Parses SseEmitter's format, events split across chunks, comments/keep-alives, multi-line data, CRLF. |
| `live-seats.spec.ts` (4) | Snapshot + live changes; `null` → reload; **a change during a load triggers a second load, and the fresh one wins**; a load error is shown. |
| `auth.interceptor.spec.ts` (3) | Bearer token to the gateway only; never to other hosts; none when logged out. |
| `admission.store.spec.ts` (2) | Per-show token; dropped when (almost) expired. |
| `problem.spec.ts` (2) | Detail + type from Problem Details; own text for 0/429. |
| `checkout.page.spec.ts` (2) | Held booking shows seat labels, total, countdown, 4 cards; an expired booking explains why and hides the form. |
| `app.spec.ts` (2) | Header shows Log in, or the user and "My bookings". |

**Browser check (manual, done for this stage).** Headless Chromium (Playwright in Docker)
went through the whole flow on the real stack:
1. Log in through Keycloak, then the waiting room admits you.
2. Pick 2 seats, then the countdown starts at 6:59.
3. Pay, then the booking is CONFIRMED.
4. A second, anonymous browser on the same seat map saw the 2 seats turn BOOKED with no
   reload.
5. My bookings lists the booking, and a reload stays logged in.
6. The declined card ends as CANCELLED with "PAYMENT_FAILED: CARD_DECLINED".

The backend is unchanged in this stage. `mvn verify` is still green with 141 tests.

---

## 2. Run it (Windows)

```powershell
.\scripts\dev.ps1 app-up     # builds the jars AND the frontend image; first run downloads Node/nginx images
.\scripts\dev.ps1 seed       # a high-demand show, sale open now
start http://localhost:4200
```

1. Open the event → **Join the queue** → log in as `user1` / `password`.
2. The queue admits you within a second (rate 50/s) → seat map with "You're in!".
3. Pick seats → **Book** → checkout: watch PENDING → SEATS_HELD (timer) → pick a card → **Pay**.
4. Open the same seat map in another browser (or a private window, not logged in): seats
   change colour live as you book.

Things to try:
- **A slow queue:** set the rate to 1/s (Stage 5 doc, section 2.2), then join with `user1`
  in one browser and `user2` in a private window. Watch the positions.
- **Cards:**
  - `0002` → CANCELLED.
  - `0119` → stays "Processing your payment…" for a while. The bank takes 5 s, past our
    2 s timeout, so the reconciler settles it.
  - `0341` → also settled by the reconciler (up to a minute).
- **Let the hold expire:** don't pay for 7 minutes → EXPIRED, seats free again on the map.
- **Cancel a CONFIRMED booking:** REFUND_PENDING → REFUNDED.
- **Fast clicks:** click a free seat while someone else books it. Yours gets unselected
  with a message.

Developing the UI:
```powershell
docker compose -f infra\docker\docker-compose.yml stop frontend   # free port 4200
.\scripts\dev.ps1 ui-dev      # edit files under frontend\src; the browser reloads
.\scripts\dev.ps1 ui-test     # unit tests + production build
```

### 2.1 Troubleshooting

| Symptom | Cause / fix |
|---|---|
| Blank page, console: `config.json` 404 or JSON error | Wrong build output or a broken `public/config.json`. |
| Login says "Invalid parameter: redirect_uri" | The app isn't on `http://localhost:4200` (Keycloak client `flashseat-frontend` only allows that). |
| Every API call fails, console says CORS | The gateway's `CORS_ALLOWED_ORIGINS` doesn't include your origin, or the gateway is down (`dev.ps1 status`). |
| "Cannot reach FlashSeat" | Gateway not running yet; services need ~60 s after `app-up`. |
| Seat map says "Reconnecting…" forever | inventory-service is down; EventSource keeps retrying by itself. |
| Not logged in after reload in some browsers | Strict third-party-cookie settings block the silent check-sso iframe; click Log in (no password needed while the Keycloak session lives). |
| `ui-dev`: port 4200 already allocated | The `frontend` container is running: stop it (see above). |
| `ui-dev` doesn't notice changes | It polls every second; saving in OneDrive folders can lag a little. |
| npm warns "install scripts not covered by allowScripts" | Harmless: those optional native helpers aren't needed for building. |

---

## 3. Check your understanding (interview questions)

1. **Walk through Authorization Code + PKCE. What does PKCE protect against, and why
   doesn't a browser app get a client secret?**
2. **Where are the tokens stored, and how does the app stay logged in after a reload?**
   *Hint: memory, Keycloak session cookie, silent check-sso iframe.*
3. **Why does the interceptor check the URL before adding the token?**
4. **The seat map uses `EventSource`, the waiting room uses `fetch`. Why the difference?**
5. **Explain "stream first, then snapshot". What goes wrong the other way round? What
   does `LiveSeats` do with a change that arrives while the snapshot is loading?**
6. **Where does the Idempotency-Key come from, and when does it change? Why not generate
   it in an HTTP interceptor?** *Hint: a retry of the same action must reuse it.*
7. **The booking API returns 202. How does the UI find out the result, and why polling
   here but SSE for the seat map?**
8. **What are signals, and what does "zoneless" mean for when the screen updates?**
9. **Why is `config.json` loaded at runtime instead of compiled in? What does nginx do
   so a reload on `/events/123` works, and why is `index.html` never cached?**
10. **The admission token is kept in sessionStorage. Is that a security problem?**
    *Hint: what does the gateway check?*

---

## 4. What's next: Stage 7

**Observability:**
- Prometheus metrics from every service: bookings by status, waiting-room queue size,
  hold expiries, outbox lag.
- Grafana dashboards, provisioned automatically.
- Traces across the gateway, services and Kafka hops with OpenTelemetry → Jaeger (one
  trace per booking saga).
- Logs in Loki, correlated by trace id and the `X-Correlation-Id` we've carried since
  Stage 1.
- Alert rules.
