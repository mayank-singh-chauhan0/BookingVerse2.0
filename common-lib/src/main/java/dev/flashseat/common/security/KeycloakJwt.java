package dev.flashseat.common.security;

import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;

/**
 * One shared recipe for turning a validated Keycloak JWT into a Spring Security
 * {@code Authentication}, so the gateway and every service agree on it:
 * <ul>
 *   <li>authorities = Keycloak realm roles ({@code ROLE_USER}, {@code ROLE_ADMIN}, ...)</li>
 *   <li>principal name = the Keycloak username ({@code preferred_username}),
 *       which is readable in logs. For storing ownership (e.g. "who organizes this
 *       event") use the token's {@code sub} claim instead: usernames can change,
 *       {@code sub} never does.</li>
 * </ul>
 */
public final class KeycloakJwt {

    public static final String USERNAME_CLAIM = "preferred_username";

    private KeycloakJwt() {
    }

    public static JwtAuthenticationConverter authenticationConverter() {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(new KeycloakRealmRoleConverter());
        converter.setPrincipalClaimName(USERNAME_CLAIM);
        return converter;
    }
}
