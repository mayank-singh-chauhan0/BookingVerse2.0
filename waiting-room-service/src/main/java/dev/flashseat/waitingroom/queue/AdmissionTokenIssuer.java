package dev.flashseat.waitingroom.queue;

import java.time.Instant;
import java.util.UUID;

import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.stereotype.Component;

import com.nimbusds.jose.jwk.source.ImmutableSecret;

import dev.flashseat.common.waitingroom.WaitingRoomContract;
import dev.flashseat.waitingroom.config.WaitingRoomProperties;

/**
 * Signs admission tokens: "user X may book show Y until time Z".
 *
 * <p>A JWT, so the gateway can check it WITHOUT calling us or Redis: verify
 * the signature, the issuer and the expiry, then compare {@code sub} and
 * {@code showId} with the request. That keeps the hot path (every booking
 * request) cheap.
 *
 * <p><b>HS256 (shared secret)</b> because both sides are ours. The trade-off:
 * the gateway holds the same secret, so it COULD mint tokens. RS256 (private
 * key here, public key at the gateway) removes that, at the cost of key-pair
 * management; a reasonable next step for production.
 */
@Component
public class AdmissionTokenIssuer {

    private final JwtEncoder encoder;

    public AdmissionTokenIssuer(WaitingRoomProperties properties) {
        this.encoder = new NimbusJwtEncoder(
                new ImmutableSecret<>(WaitingRoomContract.admissionKey(properties.admissionSecret())));
    }

    public String issue(String userId, UUID showId, Instant issuedAt, Instant expiresAt) {
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(WaitingRoomContract.TOKEN_ISSUER)
                .subject(userId)
                .claim(WaitingRoomContract.SHOW_ID_CLAIM, showId.toString())
                .issuedAt(issuedAt)
                .expiresAt(expiresAt)
                .id(UUID.randomUUID().toString())
                .build();
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        return encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
    }
}
