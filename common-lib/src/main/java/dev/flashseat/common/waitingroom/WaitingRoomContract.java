package dev.flashseat.common.waitingroom;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

/**
 * What the waiting-room service and the API gateway must agree on, in one place.
 *
 * <ul>
 *   <li><b>Redis keys.</b> The waiting room writes a show's config key when the
 *       show is high-demand; the gateway only asks "does this key exist?" to
 *       decide whether a booking needs an admission token.</li>
 *   <li><b>The admission token.</b> A short-lived JWT the waiting room signs
 *       (HMAC-SHA256) and the gateway verifies, with the same shared secret.</li>
 * </ul>
 *
 * <p><b>Key format:</b> {@code wr:{<showId>}:<part>}. The {@code {...}} is a
 * Redis Cluster hash tag (as for seat holds): all keys of one show live on one
 * node, so the admission Lua script may touch several of them.
 */
public final class WaitingRoomContract {

    /** Request header carrying the admission token on POST /api/bookings. */
    public static final String ADMISSION_HEADER = "X-Admission-Token";

    /** "iss" of admission tokens: a Keycloak token can never pass as one, and vice versa. */
    public static final String TOKEN_ISSUER = "flashseat-waiting-room";

    /** Claim holding the show the token admits to. "sub" holds the user (Keycloak's sub). */
    public static final String SHOW_ID_CLAIM = "showId";

    /** HS256 needs a key of at least 256 bits. */
    private static final int MIN_SECRET_BYTES = 32;

    private WaitingRoomContract() {
    }

    /** Hash: rate, saleOpensAt, saleClosesAt. Exists only for high-demand shows. */
    public static String configKey(UUID showId) {
        return "wr:{" + showId + "}:config";
    }

    /** Sorted set of waiting user ids, score = place in line. */
    public static String queueKey(UUID showId) {
        return "wr:{" + showId + "}:queue";
    }

    /** Sorted set of admitted user ids, score = when they were admitted (epoch ms). */
    public static String admittedKey(UUID showId) {
        return "wr:{" + showId + "}:admitted";
    }

    /** When the last admission batch ran (epoch ms, Redis clock). */
    public static String lastAdmitKey(UUID showId) {
        return "wr:{" + showId + "}:last-admit";
    }

    /** Set of show ids whose queue is open: what the admission ticker walks through. */
    public static final String ACTIVE_SHOWS_KEY = "wr:shows";

    /**
     * The shared HMAC key. Refuses short secrets: a weak key would let anyone
     * forge admission tokens by brute force.
     */
    public static SecretKey admissionKey(String secret) {
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < MIN_SECRET_BYTES) {
            throw new IllegalArgumentException("The admission token secret must be at least "
                    + MIN_SECRET_BYTES + " bytes long");
        }
        return new SecretKeySpec(bytes, "HmacSHA256");
    }
}
