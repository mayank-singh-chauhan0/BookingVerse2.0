package dev.flashseat.gateway.filter;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import javax.crypto.SecretKey;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.factory.AbstractGatewayFilterFactory;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import dev.flashseat.common.waitingroom.WaitingRoomContract;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The bouncer in front of POST /api/bookings: for a HIGH-DEMAND show you may
 * only book once the waiting room has let you in.
 *
 * <p>Used in application.yml as the filter {@code WaitingRoom} (Spring Cloud
 * Gateway strips the "GatewayFilterFactory" suffix from the class name).
 *
 * <h2>What it checks</h2>
 * <ol>
 *   <li>Read {@code showId} from the JSON body. The body is a stream that can
 *       only be read once, so the {@code CacheRequestBody} filter, which runs
 *       just before this one, reads it into memory first. The same cached bytes
 *       are then forwarded to booking-service.</li>
 *   <li>Is the show high-demand? Its {@code wr:{showId}:config} key exists in
 *       Redis (the waiting-room service creates it). If not, let the request
 *       through: normal shows have no queue.</li>
 *   <li>Otherwise an {@code X-Admission-Token} header is required: a JWT the
 *       waiting room signed with the shared HS256 secret. It must
 *       <ul>
 *         <li>have a valid signature, issuer and expiry,</li>
 *         <li>belong to THIS user (its {@code sub} equals the Keycloak token's
 *             {@code sub}), so a token can't be passed to a friend,</li>
 *         <li>be for THIS show, so a token for a quiet show doesn't open a
 *             busy one.</li>
 *       </ul></li>
 * </ol>
 * A failed check gets 403 with an RFC 7807 body, like every other FlashSeat error.
 *
 * <h2>Why check the token here and not in booking-service?</h2>
 * Checking it at the edge drops queue-jumpers before they cost a Kafka message
 * or a DB row. Verifying an HMAC is microseconds and needs no network call:
 * that's why the admission token is a self-contained JWT rather than an id
 * we'd have to look up.
 *
 * <h2>If Redis is down</h2>
 * We answer 503 (fail CLOSED). The rate limiter does the opposite (fails open).
 * The difference: without the rate limiter we lose some protection; without
 * this check, the flash-sale crowd would skip the queue and hit booking-service
 * all at once, which is exactly what the waiting room exists to prevent.
 */
@Component
public class WaitingRoomGatewayFilterFactory extends AbstractGatewayFilterFactory<Object> {

    private static final Logger log = LoggerFactory.getLogger(WaitingRoomGatewayFilterFactory.class);

    /** Same base as common-lib's GlobalExceptionHandler, so clients see one error format. */
    private static final String TYPE_BASE = "https://flashseat.dev/errors/";

    private final ReactiveStringRedisTemplate redis;
    private final JsonMapper jsonMapper;
    private final NimbusReactiveJwtDecoder admissionDecoder;

    public WaitingRoomGatewayFilterFactory(ReactiveStringRedisTemplate redis, JsonMapper jsonMapper,
            @Value("${flashseat.waiting-room.admission-secret}") String admissionSecret) {
        super(Object.class);
        this.redis = redis;
        this.jsonMapper = jsonMapper;

        // A private decoder for admission tokens only. It is NOT a Spring bean:
        // a second ReactiveJwtDecoder bean would confuse the Keycloak setup,
        // which looks for exactly one.
        SecretKey key = WaitingRoomContract.admissionKey(admissionSecret);
        this.admissionDecoder = NimbusReactiveJwtDecoder.withSecretKey(key)
                .macAlgorithm(MacAlgorithm.HS256)   // only HS256: never let the token pick its own algorithm
                .build();
        // Default validators (exp/nbf with 60 s clock skew) + "iss must be the waiting room"
        this.admissionDecoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(WaitingRoomContract.TOKEN_ISSUER));
    }

    @Override
    public GatewayFilter apply(Object config) {
        return (exchange, chain) -> {
            Optional<UUID> showId = showIdFromBody(exchange);
            if (showId.isEmpty()) {
                // No readable showId: not our job to judge. booking-service
                // validates the body and answers 400 itself.
                return chain.filter(exchange);
            }

            return redis.hasKey(WaitingRoomContract.configKey(showId.get()))
                    .map(Optional::of)
                    // Only the Redis call is guarded here. chain.filter() is called
                    // AFTER this, so a booking-service error is never turned into a 503.
                    .onErrorResume(error -> {
                        log.warn("Waiting-room check failed, Redis unavailable: {}", error.toString());
                        return Mono.just(Optional.empty());
                    })
                    .flatMap(highDemand -> {
                        if (highDemand.isEmpty()) {
                            return problem(exchange.getResponse(), HttpStatus.SERVICE_UNAVAILABLE,
                                    "waiting-room-unavailable",
                                    "The waiting room can't be checked right now. Please try again shortly.");
                        }
                        if (!highDemand.get()) {
                            return chain.filter(exchange);   // normal show: no queue
                        }
                        return checkAdmission(exchange, showId.get())
                                .flatMap(reason -> reason.isPresent()
                                        ? problem(exchange.getResponse(), HttpStatus.FORBIDDEN,
                                                reason.get().type(), reason.get().detail())
                                        : chain.filter(exchange));
                    });
        };
    }

    /** Empty = admitted; otherwise why not. */
    private Mono<Optional<Rejection>> checkAdmission(ServerWebExchange exchange, UUID showId) {
        String token = exchange.getRequest().getHeaders().getFirst(WaitingRoomContract.ADMISSION_HEADER);
        if (token == null || token.isBlank()) {
            return Mono.just(Optional.of(new Rejection("admission-required",
                    "This show uses a waiting room. Join the queue at /api/waiting-room/" + showId
                            + "/join and send the admission token in the "
                            + WaitingRoomContract.ADMISSION_HEADER + " header.")));
        }

        // The route requires login, so the principal is always a Keycloak JWT here.
        Mono<String> userId = exchange.getPrincipal()
                .cast(JwtAuthenticationToken.class)
                .map(authentication -> authentication.getToken().getSubject());

        return Mono.zip(userId, admissionDecoder.decode(token))
                .map(pair -> mismatch(pair.getT2(), pair.getT1(), showId))
                // Bad signature, expired, wrong issuer, not a JWT at all...
                .onErrorResume(JwtException.class, error -> Mono.just(Optional.of(new Rejection(
                        "admission-invalid", "The admission token is invalid or has expired. Rejoin the queue."))));
    }

    private static Optional<Rejection> mismatch(Jwt admission, String userId, UUID showId) {
        if (!userId.equals(admission.getSubject())) {
            return Optional.of(new Rejection("admission-invalid", "The admission token belongs to another user."));
        }
        if (!showId.toString().equals(admission.getClaimAsString(WaitingRoomContract.SHOW_ID_CLAIM))) {
            return Optional.of(new Rejection("admission-invalid", "The admission token is for a different show."));
        }
        return Optional.empty();
    }

    /** The body CacheRequestBody stored (as a String, see bodyClass in application.yml). */
    private Optional<UUID> showIdFromBody(ServerWebExchange exchange) {
        Object body = exchange.getAttribute(ServerWebExchangeUtils.CACHED_REQUEST_BODY_ATTR);
        if (!(body instanceof String json) || json.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode showId = jsonMapper.readTree(json).path("showId");
            return showId.isString() ? Optional.of(UUID.fromString(showId.asString())) : Optional.empty();
        } catch (RuntimeException notJsonOrNotUuid) {
            // Jackson 3 exceptions are unchecked; UUID.fromString throws IllegalArgumentException
            return Optional.empty();
        }
    }

    /**
     * Writes an RFC 7807 body by hand: this is a gateway filter, so the
     * servlet-only GlobalExceptionHandler from common-lib doesn't run here.
     */
    private Mono<Void> problem(ServerHttpResponse response, HttpStatus status, String type, String detail) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", TYPE_BASE + type);
        body.put("title", status.getReasonPhrase());
        body.put("status", status.value());
        body.put("detail", detail);

        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        byte[] bytes = jsonMapper.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
        return response.writeWith(Mono.just(response.bufferFactory().wrap(bytes)));
    }

    private record Rejection(String type, String detail) {
    }
}
