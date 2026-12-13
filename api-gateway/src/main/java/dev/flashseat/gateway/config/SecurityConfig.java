package dev.flashseat.gateway.config;

import java.util.List;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.ReactiveJwtAuthenticationConverterAdapter;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.reactive.CorsConfigurationSource;
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource;

import dev.flashseat.common.security.KeycloakJwt;
import reactor.core.publisher.Mono;

/**
 * Security rules for every request entering the platform.
 *
 * <p>The gateway is an OAuth2 <b>resource server</b>: it doesn't log users in.
 * Keycloak does that. The gateway checks the JWT access token on each request:
 * signature (using Keycloak's public keys), expiry, and issuer.
 *
 * <p>Each downstream service will ALSO validate the token (defence in depth),
 * so a request that somehow bypasses the gateway is still rejected.
 */
@Configuration
@EnableWebFluxSecurity
public class SecurityConfig {

    @Bean
    SecurityWebFilterChain securityWebFilterChain(ServerHttpSecurity http) {
        return http
                // No cookies or sessions: every request carries a Bearer token, so CSRF doesn't apply.
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .cors(Customizer.withDefaults())
                .authorizeExchange(exchanges -> exchanges
                        // Health checks: used by Docker / Kubernetes, must not need a token
                        .pathMatchers("/actuator/health/**", "/actuator/info").permitAll()
                        // Prometheus scrapes without a token. The gateway IS public, so in Stage 9
                        // the Ingress blocks /actuator/** from the internet; scrapes come from inside.
                        .pathMatchers("/actuator/prometheus").permitAll()
                        // CORS pre-flight requests never carry tokens
                        .pathMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        // Browsing events, venues and seat maps is public. (Organizers
                        // need to look up venue ids to create shows.)
                        .pathMatchers(HttpMethod.GET, "/api/events/**", "/api/venues/**",
                                "/api/shows/*/seats/**").permitAll()
                        // Admin-only operations: creating/changing venues, actuator internals
                        .pathMatchers("/api/venues/**", "/actuator/**").hasRole("ADMIN")
                        // Everything else requires a valid token
                        .anyExchange().authenticated())
                .oauth2ResourceServer(oauth2 -> oauth2
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter())))
                .build();
    }

    /**
     * Builds the Spring Security "Authentication" object from a validated JWT:
     * <ul>
     *   <li>authorities come from Keycloak realm roles (ROLE_USER, ROLE_ADMIN, ...)</li>
     *   <li>the principal name is the Keycloak username, not the opaque "sub" UUID</li>
     * </ul>
     */
    private Converter<Jwt, Mono<AbstractAuthenticationToken>> jwtAuthenticationConverter() {
        // Same recipe as every servlet service (common-lib), wrapped for WebFlux
        return new ReactiveJwtAuthenticationConverterAdapter(KeycloakJwt.authenticationConverter());
    }

    /** Lets the Angular dev server (http://localhost:4200) call the API from the browser. */
    @Bean
    CorsConfigurationSource corsConfigurationSource(CorsProperties corsProperties) {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(corsProperties.allowedOrigins());
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("Authorization", "Content-Type", "Idempotency-Key",
                "X-Admission-Token", "X-Correlation-Id"));
        // Exposed = readable by browser JavaScript. Location: where to poll a new booking;
        // Idempotent-Replayed: "this answer is a replay of your earlier request";
        // X-RateLimit-Remaining: lets the UI slow down before it hits 429
        config.setExposedHeaders(List.of("X-Correlation-Id", "Location", "Idempotent-Replayed",
                "X-RateLimit-Remaining"));
        config.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }
}
