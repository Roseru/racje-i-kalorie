package pl.roseru.calorie.registration;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import org.keycloak.common.util.Time;
import org.keycloak.sessions.AuthenticationSessionModel;
import org.keycloak.services.validation.Validation;

final class Proof {
    static final int LIFETIME = 300;
    static final String PREFIX = "calorie.registration.proof.";
    static final String PENDING_ID = PREFIX + "id";
    static final String VERIFIED_EMAIL = PREFIX + "verified-email";
    static final String VERIFIED_UNTIL = PREFIX + "verified-until";

    private Proof() {}

    static String email(String value) {
        if (value == null) throw new IllegalArgumentException("Email required");
        String result = value.strip().toLowerCase(Locale.ROOT);
        if (result.length() > 254 || !Validation.isEmailValid(result))
            throw new IllegalArgumentException("Invalid email");
        return result;
    }

    static String verified(AuthenticationSessionModel auth) {
        if (auth == null) return null;
        try {
            long until = Long.parseLong(auth.getAuthNote(VERIFIED_UNTIL));
            return until > Time.currentTime() ? email(auth.getAuthNote(VERIFIED_EMAIL)) : null;
        } catch (IllegalArgumentException error) { return null; }
    }

    static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }
}
