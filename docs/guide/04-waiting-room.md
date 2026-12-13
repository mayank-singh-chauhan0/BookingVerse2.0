# 4. Waiting room (`waiting-room-service`)

5,000 people want 500 seats in the same second. Without a queue, they all hit the booking service at once. The waiting room puts them in line and lets in a fixed number per second (50 by default).

It has **no database**, only Redis. A queue lives for a few hours and must be fast.

## How the queue works

Redis has *sorted sets*: lists that sort themselves by a number. That is exactly a queue.

| Redis key | Type | Content |
|---|---|---|
| `wr:{show}:config` | hash | Speed, sale start, sale end. **If it exists, the show has a queue.** The gateway checks this |
| `wr:{show}:queue` | sorted set | User → place in line |
| `wr:{show}:admitted` | sorted set | User → time they were let in |
| `wr:{show}:last-admit` | text | When the last group was let in |
| `wr:shows` | set | All shows with an open queue |

**Who is first?**

- *After* the sale starts: whoever comes first.
- *Before* it starts: a **random** place. Otherwise bots that refresh fastest would always win.

**Letting people in** ([admit.lua](../../waiting-room-service/src/main/resources/scripts/admit.lua)), once a second:

1. How much time has passed since the last group? (by Redis's clock)
2. Time × speed = how many may go in.
3. Move that many from `queue` to `admitted`.

A Lua script in Redis runs alone, with nothing in between. So **every** instance can call it every second, and the speed is still right: a second call 5 ms later finds that almost no time has passed and lets in nobody. No lock is needed.

## The files

| File | What it does | Why it is like this |
|---|---|---|
| [WaitingRoomApplication](../../waiting-room-service/src/main/java/dev/flashseat/waitingroom/WaitingRoomApplication.java) | Start class | Uses only the Kafka retries from common-lib, not the outbox, because there is no database |
| [ShowEventsListener](../../waiting-room-service/src/main/java/dev/flashseat/waitingroom/messaging/ShowEventsListener.java) | Reads `show.created`. Popular show → open a queue | Has its own consumer group, so it gets every message that inventory gets |
| [WaitingRoomController](../../waiting-room-service/src/main/java/dev/flashseat/waitingroom/api/WaitingRoomController.java) | `join`, `status`, `stream`, leave, and changing the speed (admins) | Joining twice keeps your place |
| [WaitingRoomService](../../waiting-room-service/src/main/java/dev/flashseat/waitingroom/queue/WaitingRoomService.java) | The rules: place in line, waiting time, is the admission still valid? | Keeps nothing in memory, so any instance can answer anybody |
| [QueueStore](../../waiting-room-service/src/main/java/dev/flashseat/waitingroom/queue/QueueStore.java) | All Redis commands in one class | The keys delete themselves one hour after the sale |
| [admit.lua](../../waiting-room-service/src/main/resources/scripts/admit.lua) | Lets the next group in | Atomic, see above |
| [AdmissionTicker](../../waiting-room-service/src/main/java/dev/flashseat/waitingroom/queue/AdmissionTicker.java) | Calls the script every second for each show, and reports the queue length | A problem with one show doesn't stop the others |
| [AdmissionTokenIssuer](../../waiting-room-service/src/main/java/dev/flashseat/waitingroom/queue/AdmissionTokenIssuer.java) | Creates the admission token (a signed JWT, valid 10 minutes) | The gateway can check it alone, without asking anybody |
| [QueueStatus](../../waiting-room-service/src/main/java/dev/flashseat/waitingroom/queue/QueueStatus.java) | The answer: WAITING, ADMITTED, position, token | One format for all endpoints |
| [QueueStreams](../../waiting-room-service/src/main/java/dev/flashseat/waitingroom/api/QueueStreams.java) | Sends each waiting browser its position once a second (SSE) | An open stream costs a connection, not a thread |
| [WaitingRoomProperties](../../waiting-room-service/src/main/java/dev/flashseat/waitingroom/config/WaitingRoomProperties.java) | Typed settings | - |
| [KafkaConfig](../../waiting-room-service/src/main/java/dev/flashseat/waitingroom/config/KafkaConfig.java), [SecurityConfig](../../waiting-room-service/src/main/java/dev/flashseat/waitingroom/config/SecurityConfig.java) | The topic; who may do what | - |
| [application.yml](../../waiting-room-service/src/main/resources/application.yml), [Dockerfile](../../waiting-room-service/Dockerfile), [pom.xml](../../waiting-room-service/pom.xml) | Settings, image, dependencies | - |

## Can you explain it?

1. Why a sorted set and not a normal list?
2. Why SSE and not WebSocket?
3. Two instances let people in at the same moment. Do too many get in?
4. Why is the admission a JWT?
5. What happens when the user reloads the page?

<details><summary>Short answers</summary>

1. It finds a position quickly (`ZRANK`), ignores people who join twice, and sorts by any number, also a random one.
2. The data flows only from server to browser. SSE is normal HTTP and simpler.
3. No. The script reads and updates the last time atomically. Together they let in the right number.
4. The gateway checks the signature itself. No network call for each booking.
5. Nothing is lost. The place is stored in Redis, not in the connection.

</details>
