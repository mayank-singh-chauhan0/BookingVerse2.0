package dev.flashseat.common.security;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/**
 * The logged-in user, as the service layer needs to see them.
 *
 * <p>Controllers turn Spring Security's {@link JwtAuthenticationToken} into this
 * small record and pass it down. Services then don't depend on Spring Security
 * types at all, and unit tests can simply write {@code new CurrentUser("u1", "user1", false)}.
 *
 * @param userId   Keycloak's stable user id (the token's {@code sub} claim); store THIS as owner
 * @param username human-readable name, for logs and messages only
 * @param admin    true if the user has the ADMIN realm role
 */
public record CurrentUser(String userId, String username, boolean admin) {

    public static CurrentUser from(JwtAuthenticationToken authentication) {
        boolean admin = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch("ROLE_ADMIN"::equals);
        return new CurrentUser(authentication.getToken().getSubject(), authentication.getName(), admin);
    }
}
