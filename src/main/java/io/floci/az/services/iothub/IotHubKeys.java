package io.floci.az.services.iothub;

import java.security.SecureRandom;
import java.util.Base64;

/** The symmetric keys IoT Hub issues, for its shared access policies and for its devices alike. */
final class IotHubKeys {

    /** Azure's keys are 32 random bytes. */
    static final int KEY_BYTES = 32;
    /** The shortest key a client may set. */
    static final int MIN_KEY_BYTES = 16;
    /** The longest key a client may set. */
    static final int MAX_KEY_BYTES = 64;

    private IotHubKeys() {
    }

    /** A new key as Azure issues one: {@value #KEY_BYTES} random bytes, base64. */
    static String newKey(SecureRandom random) {
        byte[] key = new byte[KEY_BYTES];
        random.nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    /** Whether a key a client sets is one IoT Hub accepts: base64 of 16 to 64 bytes. */
    static boolean valid(String key) {
        try {
            int length = Base64.getDecoder().decode(key).length;
            return length >= MIN_KEY_BYTES && length <= MAX_KEY_BYTES;
        } catch (IllegalArgumentException notBase64) {
            return false;
        }
    }

    /**
     * Whether a key a client sent counts as left out, so a new one is issued: absent, or text that is empty or blank.
     * Shared access policies and devices read their keys alike.
     */
    static boolean leftOut(Object sent) {
        return sent == null || (sent instanceof String text && text.isBlank());
    }

    /** Why a key {@code what} names was refused: it is not {@link #valid}. */
    static String invalidKey(String what) {
        return "The " + what + " must be base64 of " + MIN_KEY_BYTES + " to " + MAX_KEY_BYTES + " bytes.";
    }
}
