package dev.flashseat.common.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Collection;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;

class KeycloakRealmRoleConverterTest {

    private final KeycloakRealmRoleConverter converter = new KeycloakRealmRoleConverter();

    @Test
    void mapsRealmRolesToSpringAuthoritiesWithRolePrefix() {
        Jwt jwt = jwtWithClaim("realm_access", Map.of("roles", List.of("USER", "admin")));

        assertThat(authorityNames(converter.convert(jwt)))
                .containsExactlyInAnyOrder("ROLE_USER", "ROLE_ADMIN");
    }

    @Test
    void returnsEmptyWhenRealmAccessClaimIsMissing() {
        Jwt jwt = jwtWithClaim("sub", "user-123");

        assertThat(converter.convert(jwt)).isEmpty();
    }

    @Test
    void returnsEmptyWhenRolesIsNotAList() {
        Jwt jwt = jwtWithClaim("realm_access", Map.of("roles", "USER"));

        assertThat(converter.convert(jwt)).isEmpty();
    }

    @Test
    void ignoresNonStringRoleEntries() {
        Jwt jwt = jwtWithClaim("realm_access", Map.of("roles", List.of("USER", 42)));

        assertThat(authorityNames(converter.convert(jwt))).containsExactly("ROLE_USER");
    }

    private static Jwt jwtWithClaim(String name, Object value) {
        return Jwt.withTokenValue("test-token")
                .header("alg", "none")
                .claim(name, value)
                .build();
    }

    private static List<String> authorityNames(Collection<GrantedAuthority> authorities) {
        return authorities.stream().map(GrantedAuthority::getAuthority).toList();
    }
}
