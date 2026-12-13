package dev.flashseat.gateway.filter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the filter does when things go wrong, which is hard to arrange in a
 * full integration test: Redis unreachable, and a downstream error that must
 * NOT be mistaken for a Redis error.
 */
class WaitingRoomGatewayFilterFactoryTest {

    private final ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);
    private GatewayFilter filter;
    private MockServerWebExchange exchange;

    @BeforeEach
    void setUp() {
        filter = new WaitingRoomGatewayFilterFactory(redis, JsonMapper.builder().build(),
                "unit-test-admission-secret-0123456789-xyz").apply(new Object());
        exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/bookings").build());
        exchange.getAttributes().put(ServerWebExchangeUtils.CACHED_REQUEST_BODY_ATTR,
                "{\"showId\":\"" + UUID.randomUUID() + "\"}");
    }

    @Test
    void redisDownMeansFailClosedWith503() {
        given(redis.hasKey(anyString())).willReturn(Mono.error(new RedisConnectionFailureException("down")));
        AtomicBoolean forwarded = new AtomicBoolean();
        GatewayFilterChain chain = ex -> {
            forwarded.set(true);
            return Mono.empty();
        };

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(exchange.getResponse().getBodyAsString().block()).contains("waiting-room-unavailable");
        assertThat(forwarded).as("the crowd must not bypass the queue").isFalse();
    }

    @Test
    void aDownstreamErrorIsNotTurnedInto503() {
        given(redis.hasKey(anyString())).willReturn(Mono.just(false));   // normal show
        GatewayFilterChain failingChain = ex -> Mono.error(new IllegalStateException("booking-service exploded"));

        assertThatThrownBy(() -> filter.filter(exchange, failingChain).block())
                .hasMessageContaining("booking-service exploded");
        assertThat(exchange.getResponse().getStatusCode()).isNotEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }
}
