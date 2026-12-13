# 2. API gateway (`api-gateway`)

The only door into the system. The browser never talks to a service directly. The gateway checks each request and passes it to the right service.

It's the only **reactive** service (WebFlux, Netty). It hardly computes anything, it mostly waits for others. A few threads can handle thousands of open connections.

## What happens to a request

```
Request
  1. CorrelationIdFilter   gives it an id for the logs
  2. SecurityConfig        valid login token? right role?          → 401 / 403
  3. Rate limiter          too many requests from this user?       → 429
  4. Route                 which service is responsible?
  5. WaitingRoom filter    only for POST /api/bookings             → 403 / 503
  → service
```

## The files

| File | What it does | Why it is like this |
|---|---|---|
| [GatewayApplication](../../api-gateway/src/main/java/dev/flashseat/gateway/GatewayApplication.java) | Starts the gateway | - |
| [application.yml](../../api-gateway/src/main/resources/application.yml) | The **routes**: which path goes to which service. Also the rate limit: 10 requests per second, short bursts of 20 | The first matching route wins, so `POST /api/bookings` stands above `/api/bookings/**` |
| [SecurityConfig](../../api-gateway/src/main/java/dev/flashseat/gateway/config/SecurityConfig.java) | Who may do what. Looking at events and seats is public, creating venues is for admins, the rest needs a login. Also CORS | The gateway doesn't log anybody in. Keycloak does. The gateway checks the token's signature with Keycloak's public key |
| [CorsProperties](../../api-gateway/src/main/java/dev/flashseat/gateway/config/CorsProperties.java) | Which websites may call the API from a browser | A typed record instead of loose strings |
| [RateLimitConfig](../../api-gateway/src/main/java/dev/flashseat/gateway/config/RateLimitConfig.java) | Who a request is counted for: the user, or the IP address if not logged in | The counters are in Redis, so the limit holds even with several gateways |
| [HttpClientConfig](../../api-gateway/src/main/java/dev/flashseat/gateway/config/HttpClientConfig.java) | Remembers a service's address for at most 5 seconds | After a restart a service can get a new address. The gateway kept calling the old one for 10 minutes |
| [CorrelationIdFilter](../../api-gateway/src/main/java/dev/flashseat/gateway/filter/CorrelationIdFilter.java) | Gives each request an id and returns it to the client | It runs **before** security, so rejected requests have one too |
| [WaitingRoomGatewayFilterFactory](../../api-gateway/src/main/java/dev/flashseat/gateway/filter/WaitingRoomGatewayFilterFactory.java) | For popular shows: is there a valid admission token for **this** user and **this** show? | Queue jumpers are stopped before they cost anything |
| [WhoAmIController](../../api-gateway/src/main/java/dev/flashseat/gateway/web/WhoAmIController.java) | `GET /api/gateway/me`: shows who you are logged in as | Only for testing the login |
| [Dockerfile](../../api-gateway/Dockerfile) | Builds the image in two steps and runs as a normal user, not root | Libraries and our code are separate layers: after a change only the small layer is rebuilt |
| [pom.xml](../../api-gateway/pom.xml) | Dependencies | - |

## Two details interviewers like

**If Redis is down,** two filters behave in opposite ways, on purpose:

| Filter | Behaviour | Reason |
|---|---|---|
| Rate limiter | Lets everybody through ("fail open") | Better no limit for a while than no website |
| Waiting room | Answers 503 ("fail closed") | Otherwise the whole crowd hits the booking service at once |

**Why does every service check the token again?** *Defence in depth.* Somebody who gets past the gateway still can't do anything.

## Can you explain it?

1. What is the difference between 401 and 403?
2. How does the gateway know that a token is real, without asking Keycloak each time?
3. How does a token bucket work?
4. Can I give my admission token to a friend?
5. Why is the gateway reactive and the others aren't?

<details><summary>Short answers</summary>

1. 401: I don't know who you are. 403: I know, but you may not do this.
2. Keycloak signs tokens with its private key. The gateway loads the public key once and checks the signature itself.
3. Each user has a bucket with 20 tokens. Each request takes one; 10 per second come back. Empty bucket: 429.
4. No. The token contains your user id, and the gateway compares it with the one in the login token.
5. The gateway only passes things on, which fits WebFlux well. The others use blocking JDBC. With virtual threads they scale too, and the code stays simple.

</details>
