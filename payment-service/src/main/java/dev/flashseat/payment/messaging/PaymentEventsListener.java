package dev.flashseat.payment.messaging;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import dev.flashseat.common.event.EventEnvelope;
import dev.flashseat.common.event.EventEnvelopes;
import dev.flashseat.common.event.SagaEvents.PaymentRequested;
import dev.flashseat.common.event.SagaEvents.RefundRequested;
import dev.flashseat.common.event.Topics;
import dev.flashseat.common.inbox.Inbox;
import dev.flashseat.payment.service.PaymentService;
import tools.jackson.databind.json.JsonMapper;

/**
 * Kafka adapter for booking-service's payment commands.
 *
 * <p>Two steps, on purpose:
 * <ol>
 *   <li>Through the {@link Inbox}: record the request (PENDING row) in a
 *       transaction, at most once per event. If THIS fails, the message is
 *       retried (retry topic) like any other.</li>
 *   <li>After that commit: the first bank attempt. Its failures are NOT
 *       thrown back to Kafka. The request is safely recorded, and an unknown
 *       outcome is the reconciler's job, not a reason to redeliver the message.</li>
 * </ol>
 */
@Component
public class PaymentEventsListener {

    private final JsonMapper jsonMapper;
    private final Inbox inbox;
    private final PaymentService paymentService;

    public PaymentEventsListener(JsonMapper jsonMapper, Inbox inbox, PaymentService paymentService) {
        this.jsonMapper = jsonMapper;
        this.inbox = inbox;
        this.paymentService = paymentService;
    }

    @KafkaListener(topics = Topics.PAYMENT_REQUESTED)
    public void onPaymentRequested(String message) {
        EventEnvelope<PaymentRequested> envelope = EventEnvelopes.read(jsonMapper, message, PaymentRequested.class);
        AtomicReference<Optional<UUID>> created = new AtomicReference<>(Optional.empty());
        inbox.processOnce(envelope.eventId(), "payment." + Topics.PAYMENT_REQUESTED,
                () -> created.set(paymentService.register(envelope.payload())));
        created.get().ifPresent(paymentService::charge);
    }

    @KafkaListener(topics = Topics.PAYMENT_REFUND_REQUESTED)
    public void onRefundRequested(String message) {
        EventEnvelope<RefundRequested> envelope = EventEnvelopes.read(jsonMapper, message, RefundRequested.class);
        AtomicReference<Optional<UUID>> created = new AtomicReference<>(Optional.empty());
        inbox.processOnce(envelope.eventId(), "payment." + Topics.PAYMENT_REFUND_REQUESTED,
                () -> created.set(paymentService.registerRefund(envelope.payload())));
        created.get().ifPresent(paymentService::refund);
    }
}
