# Load test results

Measured on 12-13 December 2026 (Stage 8). How the tests work and what was changed: [stage guide](../stages/08-load-testing.md). The raw numbers of each run are in [raw/](raw/).

## The machine

One laptop runs **everything**: 12 containers, the databases, and the load generator itself.

| | |
|---|---|
| CPU | Intel i5-13450HX, 16 logical CPUs, shared by the system and k6 |
| Memory | 15.6 GB, of which the Docker VM has 7.6 GB |
| Services | 1 instance each, 512-768 MB per container, half of it heap |
| Tool | k6 2.4.0 in Docker, inside the same network |

So read the latencies as "what this laptop can do", not as "what FlashSeat can do". Correctness and before/after comparisons don't depend on the machine.

## Headline: 2,000 customers in 10 seconds, 500 seats, waiting room on

| Metric | Target | Result | |
|---|---|---|---|
| Seats sold twice | 0 | **0** | ✅ |
| Customers charged twice | 0 | **0** | ✅ |
| Seats sold or released at the end | all 500 | **500 sold, 0 stuck on hold** | ✅ |
| Server errors (5xx) | < 0.1% | **0 of 18,993 requests** | ✅ |
| Seat map, p99 (300 requests/s, steady) | < 100 ms | **14 ms** | ✅ |
| `POST /bookings`, p95 | < 200 ms | **292 ms** | ❌ |
| Click to seats held (through Kafka), median / p95 | - | 0.75 s / 1.07 s | |
| Pay to confirmed (bank + 4 Kafka steps), median / p95 | - | 0.74 s / 1.02 s | |
| Peak at the gateway | - | 765 requests/s | |

The one missed target: the laptop's CPU is full at that moment. `POST /bookings` itself only writes one row and answers 202.

The goal of **5,000** customers was **not** reached on this machine, see "Where it ends".

## Before and after the tuning

Same images, same protocol: restart everything, 3 small warm-up sales, then the measured runs. "Before" uses the old settings (`load-test.ps1 up -Untuned`).

**1,000 customers, 2,000 seats, no waiting room** (enough seats for everyone, so this measures how fast we can sell):

| | Before (3 runs) | After (3 runs) |
|---|---|---|
| Customers with tickets | 310 / 156 / 229 | **889 / 880 / 898** |
| Customers stuck (no answer within 60 s) | 652 / 827 / 748 | **0 / 0 / 0** |
| Click to seats held, median | 41 / 25 / 30 s | **5.9 / 7.0 / 2.6 s** |
| Server errors | 522 / 337 / 196 | 198 / 6 / 28 |

About 10% of the payments are declined on purpose, so roughly 900 is the maximum. The remaining errors in the "after" column were one more finding (the gateway's Redis timeout). With that fixed, the same test gave 912 tickets and **0 errors**.

**2,000 customers, 500 seats:**

| | Before | After | With the Redis timeout fix |
|---|---|---|---|
| Waiting room on: seats sold | **0** (the waiting room ran out of memory) | 500 | **500** |
| Waiting room on: server errors | 178,603 (every request) | 52 | **0** |
| Waiting room on: click to seats held, median | - | 4.2 s | **0.75 s** |
| Waiting room off: seats sold | **0** (booking went down) | 500 | not repeated |
| Waiting room off: server errors | 10,342 | 0 | not repeated |

**Seat map at 300 requests/s:** p95 245 → **9 ms**, p99 566 → **14 ms**. (The "before" value is from the original code on the day before.)

**Cold start:** with the old settings, the first sale of 1,000 customers right after a restart took booking-service down for good (`OutOfMemoryError`, 0 tickets).

## Where it ends

| Customers in 10 s | Waiting room | Tickets (bookings, max 250) | Server errors | Audit |
|---|---|---|---|---|
| 2,000 | on | 250 | 0 | passed |
| 3,000 | off | 250 | 0 (but 31 s to a hold) | passed |
| 3,000 | on | 247 | 3,663 of 31,729 | passed |
| 5,000 | on | 223 | 31,198 of 78,435 | passed |
| 5,000 | off | 236 | 17,624 of 30,958 | passed |

At 5,000 the **memory of the Docker VM** is the limit, not one service: 2 GB of swap were full, and even the idle catalog service paused for 3 s because its heap had been moved to disk. Nothing crashed, and everything recovered without a restart. Testing further needs a second machine for k6, or more memory.

The waiting room didn't help at 3,000 here. It protects the services *behind* it, but waiting customers poll, and on one shared machine those polls cost the same CPU the queue is meant to save.

## Idempotency

50 customers sent the same `POST /bookings` 10 times at once, then the same `/pay` 10 times at once, each with one `Idempotency-Key`. Every customer got exactly one booking and one payment.

## How far to trust this

- One laptop, one or three runs per row. Differences of 20% mean nothing; the ones above are far larger.
- JVM warm-up matters more than most settings: the same sale got 10 times faster just by repeating it. Hence the fixed protocol.
- Two fixes are code and stayed on in the "before" runs (the outbox relay's loop, Kafka listeners on platform threads), so "before" is slightly flattered.