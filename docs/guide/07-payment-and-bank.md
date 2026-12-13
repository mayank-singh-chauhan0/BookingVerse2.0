# 7. Payment and mock bank (`payment-service`, `mock-bank`)

Payment-service charges cards and gives money back. The mock bank plays the outside bank, because real payments cost money.

## Why nobody is charged twice

**The danger.** We send "charge ₹500" and get no answer. Did it work?

- Assume *no* and try again → maybe charged twice.
- Assume *no* and give up → maybe charged without a ticket.

**The most important idea in this service: "no answer" is not "failed".** [BankOutcome](../../payment-service/src/main/java/dev/flashseat/payment/service/BankOutcome.java) has exactly three results:

| Result | When | What we do |
|---|---|---|
| `Done` | The bank says: charged | Report success |
| `NotDone` | The bank says: declined | Report failure |
| `Unknown` | Timeout, error 500 | **Stay PENDING and ask later** |

**Four protections, one behind the other:**

| Protection | Stops |
|---|---|
| Idempotency key on `/pay` | The double click |
| Inbox | The same Kafka message twice |
| `UNIQUE (booking_id)` in the payment table | A second payment for the same booking |
| Our payment id as the key at the bank | A second charge when we retry |

The last one makes retrying safe: if the bank already knows the key, it returns the old charge and takes no more money.

## Three steps for each payment ([PaymentService](../../payment-service/src/main/java/dev/flashseat/payment/service/PaymentService.java))

1. **Save** the payment as PENDING. (transaction 1)
2. **Call the bank.** No transaction is open.
3. **Save the result**, two ledger lines and the message. (transaction 2)

**Why no transaction during the call?** The bank may take seconds. An open transaction would block a database connection the whole time, and there are only 20.

**A crash between 2 and 3?** The payment is still PENDING. [PaymentReconciler](../../payment-service/src/main/java/dev/flashseat/payment/service/PaymentReconciler.java) runs every 5 seconds and asks the bank: "Do you have a charge with this key?"

## When the bank has problems ([ResilientBank](../../payment-service/src/main/java/dev/flashseat/payment/bank/ResilientBank.java))

| Tool | What it does |
|---|---|
| Timeout | Waits at most 2 s |
| Retry | Up to 3 attempts, with pauses of 200 ms and 400 ms |
| Circuit breaker | If half of the last 20 calls failed: no calls for 30 s. Then 3 test calls |

The circuit breaker works like a fuse. It saves us from waiting for nothing, and the bank from being flooded while it recovers.

## The files: payment-service

| File | What it does |
|---|---|
| [PaymentEventsListener](../../payment-service/src/main/java/dev/flashseat/payment/messaging/PaymentEventsListener.java) | Receives `payment.requested` and `payment.refund-requested`. First saves (inbox), then calls the bank |
| [PaymentService](../../payment-service/src/main/java/dev/flashseat/payment/service/PaymentService.java) | Charging and refunding, in the three steps |
| [PaymentReconciler](../../payment-service/src/main/java/dev/flashseat/payment/service/PaymentReconciler.java) | Finds out what happened to open payments. If the bank still has no charge after 10 minutes: failed |
| [BankOutcome](../../payment-service/src/main/java/dev/flashseat/payment/service/BankOutcome.java) | Done, NotDone, Unknown. A `sealed interface`: the compiler makes sure that no case is forgotten |
| [BankClient](../../payment-service/src/main/java/dev/flashseat/payment/bank/BankClient.java) | The plain HTTP calls. 200 and 402 are answers, other 4xx mean "refused", 5xx "unknown" |
| [ResilientBank](../../payment-service/src/main/java/dev/flashseat/payment/bank/ResilientBank.java) | Retry and circuit breaker around it |
| [BankRejectedException](../../payment-service/src/main/java/dev/flashseat/payment/bank/BankRejectedException.java), [BankUnavailableException](../../payment-service/src/main/java/dev/flashseat/payment/bank/BankUnavailableException.java) | 4xx: never retry. 5xx: retry |
| [Payment](../../payment-service/src/main/java/dev/flashseat/payment/domain/Payment.java) | One payment. Its id is also the key at the bank |
| [PaymentStatus](../../payment-service/src/main/java/dev/flashseat/payment/domain/PaymentStatus.java) | PENDING, SUCCEEDED, FAILED, REFUNDED |
| [Refund](../../payment-service/src/main/java/dev/flashseat/payment/domain/Refund.java) | One refund, at most one per payment |
| [LedgerEntry](../../payment-service/src/main/java/dev/flashseat/payment/domain/LedgerEntry.java) | The accounts: each movement is **two** lines (double-entry bookkeeping). Never changed or deleted. If debit and credit aren't equal, there is a bug |
| [PaymentRepository](../../payment-service/src/main/java/dev/flashseat/payment/repository/PaymentRepository.java), [RefundRepository](../../payment-service/src/main/java/dev/flashseat/payment/repository/RefundRepository.java), [LedgerEntryRepository](../../payment-service/src/main/java/dev/flashseat/payment/repository/LedgerEntryRepository.java) | Database access |
| [PaymentController](../../payment-service/src/main/java/dev/flashseat/payment/api/PaymentController.java) | Read only: what happened to my payment? |
| [PaymentProperties](../../payment-service/src/main/java/dev/flashseat/payment/config/PaymentProperties.java) | Typed settings: timeouts, retries, circuit breaker |
| [PaymentApplication](../../payment-service/src/main/java/dev/flashseat/payment/PaymentApplication.java), [KafkaConfig](../../payment-service/src/main/java/dev/flashseat/payment/config/KafkaConfig.java), [SecurityConfig](../../payment-service/src/main/java/dev/flashseat/payment/config/SecurityConfig.java) | Start, topics, login |
| [application.yml](../../payment-service/src/main/resources/application.yml) | All the numbers from above |
| [V1__create_payment.sql](../../payment-service/src/main/resources/db/migration/V1__create_payment.sql) | Payments, refunds, ledger |
| [V2__create_outbox_inbox.sql](../../payment-service/src/main/resources/db/migration/V2__create_outbox_inbox.sql), [V3__create_shedlock.sql](../../payment-service/src/main/resources/db/migration/V3__create_shedlock.sql), [V4__outbox_trace_parent.sql](../../payment-service/src/main/resources/db/migration/V4__outbox_trace_parent.sql) | Outbox, inbox, ShedLock, trace column |
| [Dockerfile](../../payment-service/Dockerfile), [pom.xml](../../payment-service/pom.xml) | Image and dependencies |

## The files: mock-bank

It deliberately doesn't use common-lib, because it plays another company.

| File | What it does |
|---|---|
| [BankController](../../mock-bank/src/main/java/dev/flashseat/mockbank/BankController.java) | The API: charge, refund, look up a charge by its key |
| [Bank](../../mock-bank/src/main/java/dev/flashseat/mockbank/Bank.java) | The charges, in memory. The same key twice → the same charge |
| [TestCard](../../mock-bank/src/main/java/dev/flashseat/mockbank/TestCard.java) | The four test cards: succeeds, declined, slow (5 s), charged but the answer is lost |
| [MockBankProperties](../../mock-bank/src/main/java/dev/flashseat/mockbank/MockBankProperties.java), [MockBankApplication](../../mock-bank/src/main/java/dev/flashseat/mockbank/MockBankApplication.java) | Settings, start |
| [application.yml](../../mock-bank/src/main/resources/application.yml), [Dockerfile](../../mock-bank/Dockerfile), [pom.xml](../../mock-bank/pom.xml) | Settings, image, dependencies |

## Can you explain it?

1. The bank charges the card, but the answer gets lost. What happens? (card `4000 0000 0000 0341`)
2. Why don't you call the bank inside `@Transactional`?
3. What does a circuit breaker do? Name its three states.
4. Why is the retry outside the circuit breaker?
5. What is double-entry bookkeeping good for here?
6. When is a retry dangerous?

<details><summary>Short answers</summary>

1. We get an error 500: `Unknown`. The payment stays PENDING. The reconciler asks the bank by key, finds the charge, and reports success. The customer gets the tickets and pays once.
2. It would hold a database connection while waiting for the bank. With a slow bank, the pool would soon be empty.
3. It stops calls to a broken service. CLOSED: normal. OPEN: every call fails at once. HALF_OPEN: a few test calls.
4. So that each attempt is counted, and the breaker notices sooner that the bank is in trouble.
5. Two checks find mistakes: debit equals credit, and our total matches the bank's.
6. When the operation isn't idempotent. Without the key, each retry could charge again.

</details>
