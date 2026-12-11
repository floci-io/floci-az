package io.floci.az.services.iothub.mqtt;

import java.time.Instant;
import java.util.Map;

/**
 * A device-to-cloud message a hub has durably accepted.
 *
 * @param hub                   the hub that accepted it
 * @param deviceId              the device that sent it, as its connection was authenticated
 * @param generationId          the {@code generationId} of that device when it was authenticated, or null when not
 *                              known; a device deleted and created again under the ID has another
 * @param body                  the payload as the device sent it
 * @param systemProperties      the system properties of the topic's property bag, without their {@code $.}
 *                              prefix: {@code ct} (content type), {@code ce} (content encoding), {@code mid},
 *                              {@code cid}, ...
 * @param applicationProperties the other properties of the bag, decoded
 * @param enqueuedTime          when the hub took the message: the broker's receipt over MQTT, the request over HTTPS
 * @param id                    floci-az's identity of the accepted message, unique per message and the same each time
 *                              the message is offered again: stamped by the broker when it takes an MQTT publish,
 *                              generated for each HTTPS message. Not the device's {@code messageId} ({@code $.mid}),
 *                              which the device chooses and may repeat
 */
public record IotHubTelemetry(
        IotHubRef hub,
        String deviceId,
        String generationId,
        byte[] body,
        Map<String, String> systemProperties,
        Map<String, String> applicationProperties,
        Instant enqueuedTime,
        String id) {

    public IotHubTelemetry {
        if (id == null || id.isEmpty()) {
            throw new IllegalArgumentException("An accepted message needs its id");
        }
        systemProperties = Map.copyOf(systemProperties);
        applicationProperties = Map.copyOf(applicationProperties);
    }

    /** The {@code $.ct} the device sent, such as {@code application/json}, or null. */
    public String contentType() {
        return systemProperties.get("ct");
    }

    /** The {@code $.ce} the device sent, such as {@code utf-8}, or null. */
    public String contentEncoding() {
        return systemProperties.get("ce");
    }
}
