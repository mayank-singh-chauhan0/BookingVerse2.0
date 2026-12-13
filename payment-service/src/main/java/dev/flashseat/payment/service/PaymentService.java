package dev.flashseat.payment.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import dev.flashseat.common.event.SagaEvents.PaymentFailed;
import dev.flashseat.common.event.SagaEvents.PaymentRefunded;
import dev.flashseat.common.event.SagaEvents.PaymentRequested;
import dev.flashseat.common.event.SagaEvents.PaymentSucceeded;
import dev.flashseat.common.event.SagaEvents.RefundRequested;
import dev.flashseat.common.event.Topics;
import dev.flashseat.common.outbox.OutboxWriter;
import dev.flashseat.payment.bank.BankClient.BankCharge;
import dev.flashseat.payment.bank.BankRejectedException;
import dev.flashseat.payment.bank.ResilientBank;
import dev.flashseat.payment.config.PaymentProperties;
import dev.flashseat.payment.domain.LedgerEntry;
import dev.flashseat.payment.domain.Payment;
import dev.flashseat.payment.domain.PaymentStatus;
import dev.flashseat.payment.domain.Refund;
import dev.flashseat.payment.repository.LedgerEntryRepository;
import dev.flashseat.payment.repository.PaymentRepository;
import dev.flashseat.payment.repository.RefundRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Charges and refunds. Every operation has the same three-step shape:
 *
 * <ol>
 *   <li><b>Record the intent</b> (a PENDING row) in a short transaction.</li>
 *   <li><b>Talk to the bank OUTSIDE any transaction.</b> A bank call can take
 *       seconds; holding a database transaction (and its connection and row
 *       locks) open that long would starve everyone else.</li>
 *   <li><b>Record the outcome</b> plus the outbox message in a second short
 *       transaction. If we crash between 2 and 3, the row is still PENDING and
 *       the reconciler asks the bank what happened.</li>
 * </ol>
 *
 * The golden rule (see {@link BankOutcome}): a timeout or 5xx is UNKNOWN, never
 * "failed". Reporting it as failed would release the customer's seats while
 * the bank may well have taken their money.
 */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final LedgerEntryRepository ledger;
    private final ResilientBank bank;
    private final OutboxWriter outbox;
    private final TransactionTemplate transactionTemplate;
    private final PaymentProperties.Reconcile settings;
    private final Clock clock;
    private final MeterRegistry meters;

    public PaymentService(PaymentRepository payments, RefundRepository refunds, LedgerEntryRepository ledger,
                          ResilientBank bank, OutboxWriter outbox, TransactionTemplate transactionTemplate,
                          PaymentProperties properties, Clock clock, MeterRegistry meters) {
        this.payments = payments;
        this.refunds = refunds;
        this.ledger = ledger;
        this.bank = bank;
        this.outbox = outbox;
        this.transactionTemplate = transactionTemplate;
        this.settings = properties.reconcile();
        this.clock = clock;
        this.meters = meters;
        for (String result : new String[] {"succeeded", "failed", "unknown"}) {
            paymentOutcomes(result); // register at 0, so rate() and ratios work from the start
        }
    }

    /**
     * flashseat.payment.outcomes{result}: one count per recorded bank answer.
     * "unknown" (timeout, 5xx, breaker open) is the one to watch: each one costs
     * a reconciler round-trip, and a jump means the bank is in trouble.
     */
    private Counter paymentOutcomes(String result) {
        return Counter.builder("flashseat.payment.outcomes")
                .description("Recorded outcomes of charge attempts")
                .tag("result", result)
                .register(meters); // returns the existing counter after the first call
    }

    // =================================================================== charges

    /**
     * Step 1 for a charge. Called inside the inbox transaction.
     *
     * @return the new payment's id, or empty if this booking already has a payment
     *         (one payment per booking, also enforced by a UNIQUE constraint)
     */
    public Optional<UUID> register(PaymentRequested request) {
        if (payments.existsByBookingId(request.bookingId())) {
            log.info("Booking {} already has a payment; ignoring the new request", request.bookingId());
            return Optional.empty();
        }
        Instant now = clock.instant();
        Payment payment = Payment.request(request.bookingId(), request.userId(), request.amountPaise(),
                request.cardToken(), now.plus(settings.lease()), now);
        payments.save(payment);
        return Optional.of(payment.getId());
    }

    /** Steps 2 and 3: the first attempt, right after the request was recorded. */
    public void charge(UUID paymentId) {
        Payment payment = payments.findById(paymentId).orElseThrow();
        if (payment.getStatus() != PaymentStatus.PENDING) {
            return;
        }
        record(paymentId, chargeAtBank(payment));
    }

    /**
     * The reconciler's look at a PENDING payment. Ask the bank FIRST ("do you
     * have a charge with this key?"), and only charge if it doesn't. Charging
     * again would be safe anyway (same idempotency key), but asking first is
     * how we learn about a charge whose answer was lost.
     */
    public void reconcile(UUID paymentId) {
        Payment payment = payments.findById(paymentId).orElseThrow();
        if (payment.getStatus() != PaymentStatus.PENDING) {
            return;
        }
        BankOutcome outcome;
        try {
            Optional<BankCharge> existing = bank.findCharge(payment.getId());
            if (existing.isPresent()) {
                outcome = toOutcome(existing.get());
                log.info("Payment {}: the bank does have charge {} ({})", paymentId, existing.get().id(),
                        existing.get().status());
            } else if (payment.getCreatedAt().isBefore(clock.instant().minus(settings.giveUpAfter()))) {
                // Old enough that no request of ours can still be in flight, and
                // the bank confirms there is no charge: safe to call it failed.
                outcome = new BankOutcome.NotDone("BANK_UNAVAILABLE");
            } else {
                outcome = chargeAtBank(payment);
            }
        } catch (RuntimeException e) {
            outcome = new BankOutcome.Unknown(e.toString());
        }
        record(paymentId, outcome);
    }

    private BankOutcome chargeAtBank(Payment payment) {
        try {
            return toOutcome(bank.charge(payment.getId(), payment.getCardToken(), payment.getAmountPaise()));
        } catch (BankRejectedException e) {
            return new BankOutcome.NotDone("REJECTED_BY_BANK");
        } catch (RuntimeException e) {
            // Timeout, 5xx after all retries, circuit breaker open: we don't know
            return new BankOutcome.Unknown(e.toString());
        }
    }

    private static BankOutcome toOutcome(BankCharge charge) {
        return charge.succeeded() ? new BankOutcome.Done(charge.id())
                : new BankOutcome.NotDone(charge.declineCode() == null ? "DECLINED" : charge.declineCode().toUpperCase());
    }

    /** Step 3 for a charge: one transaction for the payment row, the ledger and the outbox message. */
    private void record(UUID paymentId, BankOutcome outcome) {
        try {
            String result = transactionTemplate.execute(tx -> {
                Payment payment = payments.findById(paymentId).orElseThrow();
                if (payment.getStatus() != PaymentStatus.PENDING) {
                    return null; // someone else (the reconciler or the first attempt) already recorded it
                }
                Instant now = clock.instant();
                switch (outcome) {
                    case BankOutcome.Done done -> {
                        payment.succeeded(done.bankId(), now);
                        ledger.saveAll(LedgerEntry.forCharge(payment, now));
                        outbox.write(Topics.PAYMENT_SUCCEEDED, key(payment), new PaymentSucceeded(
                                payment.getBookingId(), payment.getId().toString(), payment.getAmountPaise()));
                        log.info("Payment {} for booking {}: SUCCEEDED ({})", paymentId, payment.getBookingId(),
                                done.bankId());
                        return "succeeded";
                    }
                    case BankOutcome.NotDone notDone -> {
                        payment.failed(notDone.reason(), now);
                        outbox.write(Topics.PAYMENT_FAILED, key(payment),
                                new PaymentFailed(payment.getBookingId(), notDone.reason()));
                        log.info("Payment {} for booking {}: FAILED ({})", paymentId, payment.getBookingId(),
                                notDone.reason());
                        return "failed";
                    }
                    case BankOutcome.Unknown unknown -> {
                        payment.outcomeUnknown(unknown.error(), now.plus(backoff(payment.getAttempts() + 1)), now);
                        log.warn("Payment {}: outcome unknown after attempt {} ({}); will check with the bank",
                                paymentId, payment.getAttempts(), unknown.error());
                        return "unknown";
                    }
                }
            });
            if (result != null) {
                paymentOutcomes(result).increment(); // only after the commit: counts what was really recorded
            }
        } catch (OptimisticLockingFailureException e) {
            log.info("Payment {} was updated concurrently; the other update wins", paymentId);
        }
    }

    // =================================================================== refunds

    /**
     * Step 1 for a refund. Called inside the inbox transaction.
     *
     * @return the new refund's id, or empty if there is nothing (more) to refund
     */
    public Optional<UUID> registerRefund(RefundRequested request) {
        UUID paymentId;
        try {
            paymentId = UUID.fromString(request.paymentId());
        } catch (IllegalArgumentException e) {
            log.error("Refund requested for booking {} with an invalid payment id '{}'", request.bookingId(),
                    request.paymentId());
            return Optional.empty();
        }
        Optional<Payment> payment = payments.findById(paymentId);
        if (payment.isEmpty() || payment.get().getStatus() != PaymentStatus.SUCCEEDED) {
            log.warn("Refund requested for payment {} which is {}: nothing to refund", paymentId,
                    payment.map(p -> p.getStatus().name()).orElse("unknown"));
            return Optional.empty();
        }
        if (refunds.findByPaymentId(paymentId).isPresent()) {
            return Optional.empty(); // already being refunded or refunded
        }
        if (request.amountPaise() != payment.get().getAmountPaise()) {
            log.warn("Refund for payment {} asked for {} paise; refunding the full {} paise", paymentId,
                    request.amountPaise(), payment.get().getAmountPaise());
        }
        Instant now = clock.instant();
        Refund refund = Refund.request(payment.get(), request.reason(), now.plus(settings.lease()), now);
        refunds.save(refund);
        return Optional.of(refund.getId());
    }

    /** Steps 2 and 3 for a refund. Used for the first attempt and by the reconciler alike. */
    public void refund(UUID refundId) {
        Refund refund = refunds.findById(refundId).orElseThrow();
        if (refund.getStatus() != Refund.Status.PENDING) {
            return;
        }
        Payment payment = payments.findById(refund.getPaymentId()).orElseThrow();
        BankOutcome outcome;
        try {
            // Retrying is safe: refund.id is the idempotency key, so the bank refunds at most once
            outcome = new BankOutcome.Done(bank.refund(refund.getId(), payment.getBankChargeId(),
                    refund.getAmountPaise()).id());
        } catch (BankRejectedException e) {
            outcome = new BankOutcome.NotDone(e.getMessage());
        } catch (RuntimeException e) {
            outcome = new BankOutcome.Unknown(e.toString());
        }
        recordRefund(refundId, outcome);
    }

    private void recordRefund(UUID refundId, BankOutcome outcome) {
        try {
            transactionTemplate.executeWithoutResult(tx -> {
                Refund refund = refunds.findById(refundId).orElseThrow();
                if (refund.getStatus() != Refund.Status.PENDING) {
                    return;
                }
                Payment payment = payments.findById(refund.getPaymentId()).orElseThrow();
                Instant now = clock.instant();
                switch (outcome) {
                    case BankOutcome.Done done -> {
                        refund.succeeded(done.bankId(), now);
                        payment.refunded(now);
                        ledger.saveAll(LedgerEntry.forRefund(payment, refund, now));
                        outbox.write(Topics.PAYMENT_REFUNDED, key(payment), new PaymentRefunded(
                                payment.getBookingId(), payment.getId().toString(), refund.getAmountPaise(),
                                refund.getId().toString()));
                        log.info("Refund {} of payment {}: SUCCEEDED ({})", refundId, payment.getId(), done.bankId());
                    }
                    case BankOutcome.NotDone notDone -> {
                        // Should never happen for a charge we know succeeded: a person must look at it
                        refund.failed(notDone.reason(), now);
                        log.error("Refund {} of payment {} REFUSED by the bank: {}. Needs manual follow-up.",
                                refundId, payment.getId(), notDone.reason());
                    }
                    case BankOutcome.Unknown unknown -> {
                        refund.outcomeUnknown(unknown.error(), now.plus(backoff(refund.getAttempts() + 1)), now);
                        log.warn("Refund {}: outcome unknown ({}); will retry", refundId, unknown.error());
                    }
                }
            });
        } catch (OptimisticLockingFailureException e) {
            log.info("Refund {} was updated concurrently; the other update wins", refundId);
        }
    }

    /** Linear backoff: retryDelay × attempt, capped. Gives a recovering bank some air. */
    private Duration backoff(int attempt) {
        Duration delay = settings.retryDelay().multipliedBy(attempt);
        return delay.compareTo(settings.maxRetryDelay()) > 0 ? settings.maxRetryDelay() : delay;
    }

    private static String key(Payment payment) {
        return payment.getBookingId().toString();
    }
}
