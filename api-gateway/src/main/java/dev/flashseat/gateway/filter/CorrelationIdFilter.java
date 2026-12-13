package dev.flashseat.gateway.filter;

import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.core.Ordered;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import reactor.core.publisher.Mono;

/**
 * Gives every request a correlation ID and passes it to downstream services.
 *
 * <p>Why: one user click ("Book seats") touches the gateway, booking, inventory
 * and payment services. If every log line carries the same ID, you can search
 * the logs for that one ID and see the whole story. (Stage 7 adds full
 * OpenTelemetry tracing. This is the simple version that works from day one.)
 *
 * <p>If the client already sent a valid {@code X-Correlation-Id}, it's reused.
 * Otherwise a new UUID is generated. The ID is also returned in the response
 * header, so the client can quote it in bug reports.
 *
 * <p><b>Why a {@link WebFilter} and not a Gateway {@code GlobalFilter}?</b>
 * A {@code GlobalFilter} only runs for requests that matched a route and are
 * about to be proxied. Spring Security runs <i>before</i> routing, so a request
 * rejected with 401/403 would never reach it and the client would get no ID,
 * which is exactly the response a user is most likely to complain about. A
 * {@code WebFilter} wraps the whole WebFlux pipeline (security, actuator,
 * error handling, routing). The gateway forwards the <i>mutated</i> request's
 * headers, so downstream services still receive the ID.
 */
@Component
public class CorrelationIdFilter implements WebFilter, Ordered {

    public static final String HEADER = "X-Correlation-Id";

    /** Only accept safe IDs from clients: letters, digits, dashes, max 64 chars. */
    private static final Pattern VALID_ID = Pattern.compile("^[A-Za-z0-9-]{1,64}$");

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String incoming = exchange.getRequest().getHeaders().getFirst(HEADER);
        String correlationId = (incoming != null && VALID_ID.matcher(incoming).matches())
                ? incoming
                : UUID.randomUUID().toString();

        ServerHttpRequest request = exchange.getRequest().mutate()
                .headers(headers -> headers.set(HEADER, correlationId))
                .build();
        // Set the response header now, before anything else runs: once the
        // response is committed (e.g. by the 401 entry point) headers are read-only.
        exchange.getResponse().getHeaders().set(HEADER, correlationId);

        return chain.filter(exchange.mutate().request(request).build());
    }

    /**
     * Run first: before Spring Security's WebFilterChainProxy (order -100), so
     * even rejected requests get an ID, and every later filter (and the logs)
     * already sees it.
     */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
