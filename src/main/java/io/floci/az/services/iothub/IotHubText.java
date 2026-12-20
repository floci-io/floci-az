package io.floci.az.services.iothub;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/** Text that the HTTPS, MQTT and routing paths read alike. */
public final class IotHubText {

    private IotHubText() {}

    /**
     * {@code text} percent-decoded, or empty when it holds a malformed escape. A {@code +} stays a {@code +}: IoT Hub
     * encodes a space as {@code %20}, a {@code +} is literal in a path, and a SAS {@code sig} is base64 that a client
     * may leave unescaped.
     */
    public static Optional<String> percentDecode(String text) {
        try {
            return Optional.of(URLDecoder.decode(text.replace("+", "%2B"), StandardCharsets.UTF_8));
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }

    /** Whether {@code contentType}'s media type, its parameters left out, is {@code mediaType} in any case. */
    public static boolean hasMediaType(String contentType, String mediaType) {
        if (contentType == null) {
            return false;
        }
        int parameters = contentType.indexOf(';');
        return mediaType.equalsIgnoreCase((parameters < 0 ? contentType : contentType.substring(0, parameters)).trim());
    }
}
