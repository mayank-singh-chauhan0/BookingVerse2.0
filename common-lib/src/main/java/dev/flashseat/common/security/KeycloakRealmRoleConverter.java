package dev.flashseat.common.security;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.core.convert.converter.Converter;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * Turns Keycloak realm roles inside a JWT into Spring Security authorities.
 *
 * <p>Keycloak puts roles in a nested claim:
 * <pre>
 * "realm_access": { "roles": ["USER", "ADMIN"] }
 * </pre>
 * Spring Security does not know this format. By default it only reads the
 * {@code scope} claim. This converter maps each role to {@code ROLE_<NAME>}, so
 * code can use {@code hasRole("ADMIN")} or {@code @PreAuthorize("hasRole('ADMIN')")}.
 *
 * <p>Used by the gateway (reactive) and every service (servlet). It's a plain
 * class with no web dependency, so both stacks can reuse it.
 */
public class KeycloakRealmRoleConverter implements Converter<Jwt, Collection<GrantedAuthority>> {

    static final String REALM_ACCESS_CLAIM = "realm_access";
    static final String ROLES_KEY = "roles";
    static final String ROLE_PREFIX = "ROLE_";

    @Override
    public Collection<GrantedAuthority> convert(Jwt jwt) {
        Map<String, Object> realmAccess = jwt.getClaimAsMap(REALM_ACCESS_CLAIM);
        if (realmAccess == null) {
            return List.of();
        }
        if (!(realmAccess.get(ROLES_KEY) instanceof Collection<?> roles)) {
            return List.of();
        }
        return roles.stream()
                .filter(String.class::isInstance)
                .map(String.class::cast)
                .<GrantedAuthority>map(role -> new SimpleGrantedAuthority(ROLE_PREFIX + role.toUpperCase(Locale.ROOT)))
                .toList();
    }
}
