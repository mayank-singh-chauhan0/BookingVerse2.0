package dev.flashseat.booking.saga;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Limit;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import dev.flashseat.booking.config.BookingProperties;
import dev.flashseat.booking.domain.Booking;
import dev.flashseat.booking.domain.BookingStatus;
import dev.flashseat.booking.repository.BookingRepository;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;

/**
 * The saga's timeouts. A saga waits for replies, and a reply might never come
 * (the customer never pays, inventory is down). This job gives up on such
 * bookings: EXPIRED, release the seats, tell the customer.
 *
 * <ul>
 *   <li>SEATS_HELD / PAYMENT_PENDING past the hold deadline</li>
 *   <li>PENDING for longer than {@code pending-timeout} (no answer from inventory)</li>
 * </ul>
 *
 * <p>Not CONFIRMING: the customer has paid and inventory will answer; inventory
 * accepts a confirm even if the hold ran out, as long as nobody else took the seats.
 *
 * <p><b>One transaction per booking</b>, re-checking the status inside it.
 * A booking can change between the query and the update (a payment reply
 * arrives at that exact moment): then the re-check skips it, or {@code @Version}
 * makes one of the two commits fail. Either way the other side wins cleanly and
 * the sweeper moves on to the next booking.
 */
@Component
public class BookingTimeoutSweeper {

    private static final Logger log = LoggerFactory.getLogger(BookingTimeoutSweeper.class);
    private static final int BATCH_SIZE = 100;

    private final BookingRepository bookings;
    private final SagaMessages messages;
    private final TransactionTemplate transactionTemplate;
    private final BookingProperties properties;
    private final Clock clock;

    public BookingTimeoutSweeper(BookingRepository bookings, SagaMessages messages,
                                 TransactionTemplate transactionTemplate, BookingProperties properties, Clock clock) {
        this.bookings = bookings;
        this.messages = messages;
        this.transactionTemplate = transactionTemplate;
        this.properties = properties;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${flashseat.booking.sweep-interval-ms:10000}")
    @SchedulerLock(name = "booking-timeout-sweeper")
    public void sweep() {
        Instant now = clock.instant();
        List<UUID> timedOut = bookings.findTimedOut(now, now.minus(properties.pendingTimeout()),
                Limit.of(BATCH_SIZE));
        int expired = 0;
        for (UUID bookingId : timedOut) {
            try {
                if (Boolean.TRUE.equals(transactionTemplate.execute(tx -> expire(bookingId)))) {
                    expired++;
                }
            } catch (OptimisticLockingFailureException e) {
                log.info("Booking {} changed while being expired; leaving it to the other update", bookingId);
            }
        }
        if (expired > 0) {
            log.info("Expired {} booking(s)", expired);
        }
    }

    private boolean expire(UUID bookingId) {
        Booking booking = bookings.findById(bookingId).orElse(null);
        if (booking == null) {
            return false;
        }
        Instant now = clock.instant();
        BookingStatus status = booking.getStatus();
        boolean holdTimedOut = (status == BookingStatus.SEATS_HELD || status == BookingStatus.PAYMENT_PENDING)
                && booking.holdExpired(now);
        boolean pendingTimedOut = status == BookingStatus.PENDING
                && booking.getCreatedAt().isBefore(now.minus(properties.pendingTimeout()));
        if (!holdTimedOut && !pendingTimedOut) {
            return false; // changed since the query: no longer timed out
        }

        booking.expire(pendingTimedOut ? "NO_ANSWER_FROM_INVENTORY" : "HOLD_EXPIRED", now);
        // Release even for PENDING: inventory may still process the hold later.
        // (And if its seats.held arrives after this, BookingSaga releases again.)
        messages.releaseSeats(booking, "EXPIRED");
        messages.announceCancelled(booking);
        // PAYMENT_PENDING: if the payment succeeds after this, BookingSaga refunds it.
        return true;
    }
}
