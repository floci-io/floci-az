package io.floci.az.services.iothub.mqtt;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The property bag a device appends to its telemetry topic, {@code devices/{id}/messages/events/{bag}}: URL-encoded
 * {@code key=value} pairs joined by {@code &}, as IoT Hub's MQTT support documents it. A key that starts with
 * {@code $.} is a system property ({@code $.ct=application%2Fjson&$.ce=utf-8}); every other key is an application
 * property.
 *
 * @param system      the system properties, without their {@code $.} prefix
 * @param application the application properties
 */
public record IotHubPropertyBag(Map<String, String> system, Map<String, String> application) {

    private static final String SYSTEM_PREFIX = "$.";

    /**
     * Decodes {@code bag}. A pair without {@code =} is a key with an empty value; an empty pair is skipped. A
     * {@code +} stays a {@code +}, as IoT Hub encodes a space as {@code %20}. A malformed escape keeps the text as
     * sent rather than refusing a message the device has its PUBACK for already.
     */
    public static IotHubPropertyBag parse(String bag) {
        Map<String, String> system = new LinkedHashMap<>();
        Map<String, String> application = new LinkedHashMap<>();
        if (bag != null && !bag.isEmpty()) {
            for (String pair : bag.split("&")) {
                if (pair.isEmpty()) {
                    continue;
                }
                int equals = pair.indexOf('=');
                String key = decode(equals < 0 ? pair : pair.substring(0, equals));
                String value = equals < 0 ? "" : decode(pair.substring(equals + 1));
                if (key.startsWith(SYSTEM_PREFIX) && key.length() > SYSTEM_PREFIX.length()) {
                    system.put(key.substring(SYSTEM_PREFIX.length()), value);
                } else if (!key.isEmpty()) {
                    application.put(key, value);
                }
            }
        }
        return new IotHubPropertyBag(Map.copyOf(system), Map.copyOf(application));
    }

    private static String decode(String text) {
        try {
            return URLDecoder.decode(text.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformed) {
            return text;
        }
    }
}
