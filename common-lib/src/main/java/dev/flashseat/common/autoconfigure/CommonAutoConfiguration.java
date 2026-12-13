package dev.flashseat.common.autoconfigure;

import java.time.Clock;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/**
 * Beans every service gets, web or not.
 *
 * <p><b>Why a {@link Clock} bean?</b> Code that calls {@code Instant.now()}
 * directly can't be tested at a fixed time ("is this hold expired?"). Code that
 * asks an injected {@code Clock} can: a test swaps in {@code Clock.fixed(...)}.
 * {@code @ConditionalOnMissingBean} lets a test or a service define its own.
 * UTC, because all our timestamps are stored as {@code TIMESTAMPTZ} / {@code Instant}.
 */
@AutoConfiguration
public class CommonAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    Clock clock() {
        return Clock.systemUTC();
    }
}
