package dev.flashseat.gateway.config;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Type-safe binding for the {@code flashseat.cors.*} properties in application.yml.
 *
 * <p>A record with {@code @ConfigurationProperties} is safer than scattering
 * {@code @Value("${...}")} strings: typos fail at startup, and IDEs autocomplete.
 *
 * @param allowedOrigins browser origins allowed to call the API (the Angular app)
 */
@ConfigurationProperties("flashseat.cors")
public record CorsProperties(List<String> allowedOrigins) {

    public CorsProperties {
        allowedOrigins = allowedOrigins == null ? List.of() : List.copyOf(allowedOrigins);
    }
}
