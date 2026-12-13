# 8. Frontend (`frontend`)

The website, written in Angular 22. As a backend developer you don't need to know every line, but you should be able to explain how it talks to the backend.

Angular in three sentences: a **component** is one part of the screen. A **signal** is a variable that updates the screen when it changes. A **service** is a class that others use, like a Spring bean.

## Login (often asked)

1. "Log in" sends the browser to Keycloak. Our app never sees the password.
2. Keycloak sends it back with a one-time code.
3. The app exchanges the code for a token. It must prove that it started the login itself (**PKCE**), so a stolen code is useless.
4. Each API call carries the token: `Authorization: Bearer ...`.

The token is kept in memory, not in `localStorage`, where a malicious script could easily read it.

## The files

### Start and frame

| File | What it does |
|---|---|
| [main.ts](../../frontend/src/main.ts) | Loads `config.json`, then starts Angular |
| [config.json](../../frontend/public/config.json) | The addresses of the API and Keycloak. A separate file, so the same image runs everywhere |
| [app.ts](../../frontend/src/app/app.ts) | The frame: header, menu, login button |
| [app.config.ts](../../frontend/src/app/app.config.ts) | Basic setup. Checks the login before the first page appears |
| [app.routes.ts](../../frontend/src/app/app.routes.ts) | Which address shows which page. Each page is loaded when it's needed |
| [index.html](../../frontend/src/index.html), [styles.css](../../frontend/src/styles.css), [favicon.ico](../../frontend/public/favicon.ico) | Basic page, styles, icon |

### Core (talking to the backend)

| File | What it does |
|---|---|
| [api.ts](../../frontend/src/app/core/api.ts) | The normal backend calls, all in one place |
| [auth.service.ts](../../frontend/src/app/core/auth.service.ts) | Login, logout, token (refreshed before it expires) |
| [auth.interceptor.ts](../../frontend/src/app/core/auth.interceptor.ts) | Adds the token to each call, **only** to our own API |
| [auth.guard.ts](../../frontend/src/app/core/auth.guard.ts) | Some pages need a login. For convenience only: the backend does the real checking |
| [silent-check-sso.html](../../frontend/public/silent-check-sso.html) | Keeps you logged in after a reload |
| [admission.store.ts](../../frontend/src/app/core/admission.store.ts) | Remembers the admission token until it expires |
| [idempotency.ts](../../frontend/src/app/core/idempotency.ts) | One key per action. A retry uses the same one |
| [sse.ts](../../frontend/src/app/core/sse.ts) | Live streams. `EventSource` for public ones. `fetch` for the queue, because `EventSource` can't send a token |
| [problem.ts](../../frontend/src/app/core/problem.ts) | Turns backend errors into a sentence for the user |
| [models.ts](../../frontend/src/app/core/models.ts), [config.ts](../../frontend/src/app/core/config.ts) | Types: what the backend's JSON and `config.json` look like |

### Pages

| File | What it does |
|---|---|
| [event-list.page.ts](../../frontend/src/app/features/events/event-list.page.ts) | Start page with the events |
| [event-detail.page.ts](../../frontend/src/app/features/events/event-detail.page.ts) | One event with its shows. Popular show → to the queue |
| [waiting-room.page.ts](../../frontend/src/app/features/waiting-room/waiting-room.page.ts) | Your place in line, live. Goes on by itself when it's your turn |
| [seat-map.page.ts](../../frontend/src/app/features/seat-map/seat-map.page.ts) | The hall as a drawing (SVG). Choose seats and book |
| [live-seats.ts](../../frontend/src/app/features/seat-map/live-seats.ts) | Keeps the map up to date: **first** open the stream, **then** load the map. The other way round, a change in between would be missed |
| [checkout.page.ts](../../frontend/src/app/features/checkout/checkout.page.ts) | Timer, payment, result. Asks for the state every 1.5 s until it's final |
| [my-bookings.page.ts](../../frontend/src/app/features/my-bookings/my-bookings.page.ts) | Your bookings |
| [paise.pipe.ts](../../frontend/src/app/shared/paise.pipe.ts) | 25000 → ₹250.00 |

### Tests

| File | Tests |
|---|---|
| [app.spec.ts](../../frontend/src/app/app.spec.ts) | Login button and menu |
| [admission.store.spec.ts](../../frontend/src/app/core/admission.store.spec.ts) | Expired admissions are forgotten |
| [auth.interceptor.spec.ts](../../frontend/src/app/core/auth.interceptor.spec.ts) | The token never goes to another website |
| [problem.spec.ts](../../frontend/src/app/core/problem.spec.ts) | Error texts |
| [sse.spec.ts](../../frontend/src/app/core/sse.spec.ts) | Reading the stream, even when a message arrives in pieces |
| [live-seats.spec.ts](../../frontend/src/app/features/seat-map/live-seats.spec.ts) | A change while the map is loading isn't lost |
| [checkout.page.spec.ts](../../frontend/src/app/features/checkout/checkout.page.spec.ts) | Seats, total and payment form |

### Build and setup

| File | What it does |
|---|---|
| [Dockerfile](../../frontend/Dockerfile) | Step 1: Node builds the files. Step 2: nginx serves them. No Node in the final image |
| [nginx.conf](../../frontend/nginx.conf) | Unknown addresses get `index.html`, because Angular decides about the page |
| [package.json](../../frontend/package.json), [package-lock.json](../../frontend/package-lock.json) | Dependencies and their exact versions, like a `pom.xml` |
| [angular.json](../../frontend/angular.json), [tsconfig.json](../../frontend/tsconfig.json), [tsconfig.app.json](../../frontend/tsconfig.app.json), [tsconfig.spec.json](../../frontend/tsconfig.spec.json) | Build and TypeScript settings |
| [.editorconfig](../../frontend/.editorconfig), [.prettierrc](../../frontend/.prettierrc), [.gitignore](../../frontend/.gitignore), [.dockerignore](../../frontend/.dockerignore), [README.md](../../frontend/README.md) | Code style, ignored files, short instructions |

## Can you explain it?

1. How does the login work? What is PKCE for?
2. What is CORS?
3. Why does the checkout page ask again and again instead of using a live stream?
4. Why does the frontend not send the price?

<details><summary>Short answers</summary>

1. See above. PKCE protects apps that can't keep a secret, such as a website.
2. A browser only lets a page read answers from another address if that address allows it. The page is on port 4200 and the API on 8080, so the gateway must allow 4200.
3. It's simple, survives a reload, and costs one small request per user every 1.5 seconds.
4. Everything that comes from a browser can be manipulated. The price comes from inventory.

</details>
