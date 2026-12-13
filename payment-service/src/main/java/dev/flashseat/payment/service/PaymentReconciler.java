package dev.flashseat.payment.service;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Limit;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import dev.flashseat.payment.config.PaymentProperties;
import dev.flashseat.payment.repository.PaymentRepository;
import dev.flashseat.payment.repository.RefundRepository;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;

/**
 * Settles everything still PENDING whose next look is due: payments whose
 * outcome is unknown (timeout, 5xx, crash before recording the answer) and
 * refunds that haven't gone through yet.
 *
 * <p>This is what makes the "lost response" card safe: the charge request ends
 * in a 500, the payment stays PENDING, and a few seconds later this job asks
 * the bank "do you have a charge with key X?", learns that it does, and
 * reports {@code payment.succeeded}.
 *
 * <p>{@code lockAtMostFor = 5 min}: one run may make several slow bank calls,
 * far longer than the 30 s default lock.
 */
@Component
public class PaymentReconciler {

    private static final Logger log = LoggerFactory.getLogger(PaymentReconciler.class);

    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final PaymentService paymentService;
    private final PaymentProperties.Reconcile settings;
    private final Clock clock;

    public PaymentReconciler(PaymentRepository payments, RefundRepository refunds, PaymentService paymentService,
                             PaymentProperties properties, Clock clock) {
        this.payments = payments;
        this.refunds = refunds;
        this.paymentService = paymentService;
        this.settings = properties.reconcile();
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${flashseat.payment.reconcile.interval-ms:5000}")
    @SchedulerLock(name = "payment-reconciler", lockAtMostFor = "PT5M")
    public void run() {
        Instant now = clock.instant();
        for (UUID paymentId : payments.findDue(now, Limit.of(settings.batchSize()))) {
            try {
                paymentService.reconcile(paymentId);
            } catch (RuntimeException e) {
                log.error("Reconciling payment {} failed", paymentId, e);
            }
        }
        for (UUID refundId : refunds.findDue(now, Limit.of(settings.batchSize()))) {
            try {
                paymentService.refund(refundId);
            } catch (RuntimeException e) {
                log.error("Retrying refund {} failed", refundId, e);
            }
        }
    }
}
