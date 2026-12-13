package dev.flashseat.gateway.web;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/**
 * GET /api/gateway/me: shows who the gateway thinks you are.
 *
 * <p>A small debugging endpoint for Stage 1. It proves the whole login chain
 * works (Keycloak issues a token, the gateway validates it, roles are mapped)
 * before any real service exists.
 *
 * <p>This is handled by the gateway itself, not forwarded anywhere. Spring
 * checks normal {@code @RestController} mappings before gateway routes.
 */
@RestController
@RequestMapping("/api/gateway")
public class WhoAmIController {

    @GetMapping("/me")
    public Mono<Map<String, Object>> me(JwtAuthenticationToken authentication) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("username", authentication.getName());
        body.put("userId", authentication.getToken().getSubject());
        body.put("email", authentication.getToken().getClaimAsString("email"));
        body.put("roles", authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .sorted()
                .toList());
        body.put("tokenExpiresAt", authentication.getToken().getExpiresAt());
        return Mono.just(body);
    }
}
