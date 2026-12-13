package dev.flashseat.gateway.config;

import java.net.InetSocketAddress;

import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import reactor.core.publisher.Mono;

/**
 * WHO a request counts against, for the RequestRateLimiter (configured as a
 * default filter in application.yml: every route gets it).
 *
 * <ul>
 *   <li><b>Logged in:</b> the Keycloak user id ({@code sub}). Each user has
 *       their own bucket wherever they connect from, and a whole office behind
 *       one IP isn't throttled as a single user.</li>
 *   <li><b>Anonymous</b> (browsing events and seat maps): the client IP.</li>
 * </ul>
 *
 * <p><b>How the limit works</b> (Redis token bucket, a Lua script inside
 * Spring Cloud Gateway): each key has a bucket of {@code burstCapacity}
 * tokens, refilled at {@code replenishRate} per second; a request takes one.
 * Empty bucket → 429 Too Many Requests. Short bursts are fine, a sustained
 * flood is cut to the steady rate. Because the buckets live in Redis, the
 * limit holds across ALL gateway instances.
 *
 * <p><b>If Redis is down</b> the limiter lets requests through (fails open):
 * losing rate limiting for a while is better than losing the whole site.
 */
@Configuration
public class RateLimitConfig {

    @Bean
    KeyResolver userOrIpKeyResolver() {
        return exchange -> exchange.getPrincipal()
                .map(principal -> principal instanceof JwtAuthenticationToken jwt
                        ? "user:" + jwt.getToken().getSubject()
                        : "user:" + principal.getName())
                .switchIfEmpty(Mono.fromSupplier(() -> "ip:" + clientIp(exchange.getRequest().getRemoteAddress())));
    }

    /**
     * The TCP peer's address. Behind a load balancer or Kubernetes ingress that
     * is the proxy, not the user: Stage 9 will switch to the X-Forwarded-For
     * header, trusting only our own ingress (XForwardedRemoteAddressResolver).
     */
    private static String clientIp(InetSocketAddress address) {
        return address == null || address.getAddress() == null ? "unknown" : address.getAddress().getHostAddress();
    }
}
