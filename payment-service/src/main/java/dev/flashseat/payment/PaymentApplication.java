package dev.flashseat.payment;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

import dev.flashseat.common.messaging.EnableFlashSeatMessaging;

/**
 * Payment service: turns {@code payment.requested} into a charge at the bank,
 * and {@code payment.refund-requested} into a refund, reporting the outcome
 * back on Kafka. Keeps its own record of every payment, refund and ledger entry.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableFlashSeatMessaging
public class PaymentApplication {

    public static void main(String[] args) {
        SpringApplication.run(PaymentApplication.class, args);
    }
}
