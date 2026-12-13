package dev.flashseat.gateway.support;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.springframework.security.oauth2.jwt.Jwt;

/** Builds Jwt objects shaped like Keycloak's, for tests that mock the ReactiveJwtDecoder. */
public final class KeycloakJwts {

    private KeycloakJwts() {
    }

    /** A USER-role token whose {@code sub} is {@code userId}. */
    public static Jwt user(String tokenValue, String userId) {
        Instant now = Instant.now();
        return Jwt.withTokenValue(tokenValue)
                .header("alg", "RS256")
                .subject(userId)
                .issuer("http://localhost:8180/realms/flashseat")
                .issuedAt(now)
                .expiresAt(now.plusSeconds(900))
                .claim("preferred_username", "name-of-" + userId)
                .claim("realm_access", Map.of("roles", List.of("USER")))
                .build();
    }
}
