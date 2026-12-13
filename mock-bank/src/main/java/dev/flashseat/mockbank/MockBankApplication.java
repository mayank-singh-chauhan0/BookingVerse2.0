package dev.flashseat.mockbank;

import java.time.Clock;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Bean;

/**
 * A fake payment provider. Behaves like a real one where it matters for
 * FlashSeat: idempotency keys, declines, slow answers, lost answers, refunds.
 * Everything is in memory: restarting it "forgets" all charges, which is fine
 * for a mock (and a good reason why payment-service keeps its own records).
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class MockBankApplication {

    public static void main(String[] args) {
        SpringApplication.run(MockBankApplication.class, args);
    }

    /** No common-lib here (we're "a third party"), so the Clock bean is our own. */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
