package dev.flashseat.payment.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import dev.flashseat.common.error.ResourceNotFoundException;
import dev.flashseat.common.security.CurrentUser;
import dev.flashseat.payment.domain.Payment;
import dev.flashseat.payment.domain.PaymentStatus;
import dev.flashseat.payment.repository.LedgerEntryRepository;
import dev.flashseat.payment.repository.PaymentRepository;
import dev.flashseat.payment.repository.RefundRepository;

/**
 * Read-only: "what happened to the payment of my booking?" Useful to watch
 * the reconciler at work (attempts, lastError) and to see the ledger.
 * Owner or admin; anyone else gets 404, as in booking-service.
 */
@RestController
@RequestMapping("/api/payments")
public class PaymentController {

    public record RefundView(String status, String reason, int attempts, String lastError) {
    }

    public record LedgerLine(String account, String direction, long amountPaise) {
    }

    public record PaymentView(UUID id, UUID bookingId, PaymentStatus status, long amountPaise, String cardLast4,
                              int attempts, String lastError, String failureReason, Instant createdAt,
                              Instant updatedAt, RefundView refund, List<LedgerLine> ledger) {
    }

    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final LedgerEntryRepository ledger;

    public PaymentController(PaymentRepository payments, RefundRepository refunds, LedgerEntryRepository ledger) {
        this.payments = payments;
        this.refunds = refunds;
        this.ledger = ledger;
    }

    @GetMapping("/by-booking/{bookingId}")
    @Transactional(readOnly = true)
    public PaymentView byBooking(@PathVariable UUID bookingId, JwtAuthenticationToken authentication) {
        CurrentUser user = CurrentUser.from(authentication);
        Payment payment = payments.findByBookingId(bookingId)
                .filter(p -> p.getUserId().equals(user.userId()) || user.admin())
                .orElseThrow(() -> new ResourceNotFoundException("Payment of booking", bookingId));
        RefundView refund = refunds.findByPaymentId(payment.getId())
                .map(r -> new RefundView(r.getStatus().name(), r.getReason(), r.getAttempts(), r.getLastError()))
                .orElse(null);
        List<LedgerLine> lines = ledger.findByPaymentIdOrderById(payment.getId()).stream()
                .map(entry -> new LedgerLine(entry.getAccount().name(), entry.getDirection().name(),
                        entry.getAmountPaise()))
                .toList();
        return new PaymentView(payment.getId(), payment.getBookingId(), payment.getStatus(), payment.getAmountPaise(),
                payment.cardLast4(), payment.getAttempts(), payment.getLastError(), payment.getFailureReason(),
                payment.getCreatedAt(), payment.getUpdatedAt(), refund, lines);
    }
}
