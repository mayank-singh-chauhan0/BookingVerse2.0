package dev.flashseat.gateway.config;

import java.time.Duration;

import org.springframework.cloud.gateway.config.HttpClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Settings of the HTTP client the gateway uses to call our services, beyond
 * what application.yml offers.
 */
@Configuration
public class HttpClientConfig {

    /** How long "waiting-room-service is at 172.18.0.18" may be believed. */
    private static final Duration MAX_DNS_CACHE = Duration.ofSeconds(5);

    /**
     * Forget DNS answers quickly. Found during the Stage 8 load tests: a
     * restarted container can come back with a NEW IP address. Netty has its own
     * DNS cache (it doesn't use the JVM's) and keeps an answer for as long as the
     * DNS server allows. Docker's says 10 minutes. So after restarting ONE service,
     * every request to it through the gateway failed for up to 10 minutes,
     * although the service was healthy.
     *
     * <p>Open connections are reused, so this costs one DNS lookup every few
     * seconds, not one per request.
     */
    @Bean
    HttpClientCustomizer shortDnsCache() {
        return client -> client.resolver(dns -> dns.cacheMaxTimeToLive(MAX_DNS_CACHE));
    }
}
