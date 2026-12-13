package dev.flashseat.catalog.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

import dev.flashseat.common.security.KeycloakJwt;

/**
 * Who may call what, checked by the service itself (the gateway checks too:
 * defence in depth). If someone reaches port 8081 directly, bypassing the
 * gateway, these rules still apply.
 *
 * <p>Role checks live here, by URL, so they're all visible in one place.
 * Ownership checks ("is this YOUR event?") need the database and live in the
 * service layer.
 */
@Configuration
public class SecurityConfig {

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        return http
                // Bearer tokens, no cookies: CSRF attacks don't apply, no HTTP session needed
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // Prometheus scrapes without a token. Fine: services are only reachable
                        // inside the Docker/Kubernetes network (the gateway never routes /actuator).
                        .requestMatchers("/actuator/health/**", "/actuator/info", "/actuator/prometheus").permitAll()
                        .requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll()
                        // Browsing is public
                        .requestMatchers(HttpMethod.GET, "/api/events/**", "/api/venues/**").permitAll()
                        // Only admins add venues (a venue is shared by all organizers)
                        .requestMatchers(HttpMethod.POST, "/api/venues").hasRole("ADMIN")
                        // Organizers create events and their shows (admins can too)
                        .requestMatchers(HttpMethod.POST, "/api/events", "/api/events/*/shows")
                        .hasAnyRole("ORGANIZER", "ADMIN")
                        .anyRequest().authenticated())
                .oauth2ResourceServer(oauth2 -> oauth2
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(KeycloakJwt.authenticationConverter())))
                .build();
    }
}
