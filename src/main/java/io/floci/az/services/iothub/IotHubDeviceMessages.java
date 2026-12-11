package io.floci.az.services.iothub;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.JacksonConfig;
import io.floci.az.services.iothub.IotHubModels.Device;
import io.floci.az.services.iothub.IotHubModels.IotHubResource;
import io.floci.az.services.iothub.mqtt.IotHubIngress;
import io.floci.az.services.iothub.mqtt.IotHubRef;
import io.floci.az.services.iothub.mqtt.IotHubTelemetry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Device-to-cloud telemetry over HTTPS: {@code POST /devices/{deviceId}/messages/events} on the hub's host, as the
 * Azure IoT device SDKs' HTTP transports send it (the C SDK's {@code iothubtransporthttp.c}, the Java SDK's
 * {@code HttpsSingleMessage} and {@code HttpsBatchMessage}):
 * <ul>
 *   <li>One message: the request body is the message body. Application properties come as {@code iothub-app-{name}}
 *       headers, and the system properties as {@code iothub-messageid}, {@code iothub-correlationid},
 *       {@code iothub-userid}, {@code iothub-contenttype} and {@code iothub-contentencoding}.</li>
 *   <li>A batch: {@code Content-Type: application/vnd.microsoft.iothub.json}, a JSON array of
 *       {@code {"body": ..., "base64Encoded": ..., "properties": {...}}}. The body is base64 unless
 *       {@code base64Encoded} is {@code false}, and the properties use the header names.</li>
 * </ul>
 * The device signs the request with its own key, as it signs an MQTT connection ({@link IotHubSas#checkDevice}). An
 * accepted request is answered {@code 204} once message routing has taken every message.
 */
@ApplicationScoped
public class IotHubDeviceMessages {

    private static final Logger LOG = Logger.getLogger(IotHubDeviceMessages.class);

    /** Reads one JSON document: a batch with anything after its array is not read. */
    private static final ObjectReader JSON = JacksonConfig.jsonMapper().reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** IoT Hub's limit on a device-to-cloud message, body and properties together, and on a batch. */
    static final int MAX_MESSAGE_BYTES = 256 * 1024;
    /**
     * The most a request body may hold, whatever its messages count: room for a 256 KB batch's base64 bodies and the
     * JSON around them. floci-az's limit, not Azure's.
     */
    private static final int MAX_REQUEST_BYTES = 1024 * 1024;
    /**
     * What each message of a batch, and each of its properties, adds to the batch's size, as the Azure IoT C SDK's
     * HTTP transport budgets them ({@code MAXIMUM_PAYLOAD_OVERHEAD}, {@code MAXIMUM_PROPERTY_OVERHEAD}), so a batch of
     * empty messages is bounded too: at most 682 messages fit in 256 KB.
     */
    static final int BATCH_MESSAGE_OVERHEAD = 384;
    static final int BATCH_PROPERTY_OVERHEAD = 16;
    /**
     * The characters an application property's name and value may hold over HTTPS: "ASCII alphanumeric characters,
     * plus {'!', '#', '$', '%, '&', ''', '*', '+', '-', '.', '^', '_', '`', '|', '~'}" (Learn, message format).
     */
    private static final Pattern HTTPS_PROPERTY = Pattern.compile("[A-Za-z0-9!#$%&'*+\\-.^_`|~]+");

    private static final String BATCH_CONTENT_TYPE = "application/vnd.microsoft.iothub.json";
    private static final String APP_PREFIX = "iothub-app-";
    /** The system property headers, by the MQTT property bag key the router reads them under. */
    private static final Map<String, String> SYSTEM_HEADERS = Map.of(
            "iothub-messageid", "mid",
            "iothub-correlationid", "cid",
            "iothub-userid", "uid",
            "iothub-contenttype", "ct",
            "iothub-contentencoding", "ce",
            "iothub-creation-time-utc", "ctime");
    /** The creation time a batch's message carries as an application property ({@code iothub-app-...}). */
    private static final String CREATION_TIME_PROPERTY = "iothub-creation-time-utc";

    private final IotHubDevices devices;
    private final IotHubIngress ingress;

    @Inject
    public IotHubDeviceMessages(IotHubDevices devices, IotHubIngress ingress) {
        this.devices = devices;
        this.ingress = ingress;
    }

    /** Whether {@code segments}, the decoded path, address a device's telemetry endpoint. */
    static boolean addresses(List<String> segments) {
        return segments.size() == 4 && segments.get(0).equals("devices") && segments.get(2).equals("messages")
                && segments.get(3).equals("events");
    }

    /** Serves {@code POST /devices/{deviceId}/messages/events} for {@code hub}. */
    Response send(AzureRequest req, IotHubResource hub, String deviceId) {
        if (!"POST".equalsIgnoreCase(req.method())) {
            return IotHubDataPlane.error(405, "MethodNotAllowed", "Device telemetry is sent with POST.");
        }
        Optional<Device> device = devices.get(IotHubArmService.registry(req, hub), deviceId);
        Optional<String> refusal = device.isEmpty() ? Optional.of("the device is not registered")
                : IotHubSas.checkDevice(header(req, "Authorization"), IotHubArmService.hostName(req, hub.name()),
                        device.get(), Instant.now()).refusal();
        if (refusal.isPresent()) {
            // One answer for every refusal, so a caller without the device's key cannot tell which device IDs
            // exist; the reason is logged for whoever runs floci-az.
            LOG.debugv("IoT hub {0}: refused telemetry for device {1}: {2}", hub.name(), deviceId, refusal.get());
            return unauthorized();
        }
        byte[] body;
        try {
            body = read(req.bodyStream());
        } catch (IOException e) {
            return IotHubDataPlane.error(400, "ArgumentInvalid", "The request body could not be read.");
        }
        if (body.length > MAX_REQUEST_BYTES) {
            return tooLarge();
        }
        IotHubRef ref = new IotHubRef(IotHubArmService.cloudName(req), hub.name(), hub.incarnation());
        List<IotHubTelemetry> messages;
        try {
            messages = isBatch(header(req, "Content-Type")) ? batch(ref, device.get(), body)
                    : List.of(single(req, ref, device.get(), body));
        } catch (Malformed malformed) {
            return malformed.response();
        }
        for (IotHubTelemetry message : messages) {
            try {
                ingress.accept(message);
            } catch (Exception e) {
                LOG.warnv("IoT hub {0}: message routing refused a message from device {1}: {2}", hub.name(), deviceId,
                        e.getMessage());
                return IotHubDataPlane.error(500, "ServerError", "The message could not be routed; send it again.");
            }
        }
        return Response.noContent().build();
    }

    private static IotHubTelemetry single(AzureRequest req, IotHubRef hub, Device device, byte[] body)
            throws Malformed {
        Map<String, String> system = new HashMap<>();
        Map<String, String> application = new LinkedHashMap<>();
        if (req.headers() != null) {
            for (Map.Entry<String, List<String>> header : req.headers().getRequestHeaders().entrySet()) {
                if (!header.getValue().isEmpty()) {
                    property(header.getKey(), header.getValue().getFirst(), system, application);
                }
            }
        }
        return telemetry(hub, device, body, system, application);
    }

    private static List<IotHubTelemetry> batch(IotHubRef hub, Device device, byte[] body) throws Malformed {
        JsonNode items;
        try {
            items = JSON.readTree(body);
        } catch (JacksonException e) {
            throw new Malformed(badBatch("The batch is not JSON."));
        }
        if (items == null || !items.isArray() || items.isEmpty()) {
            throw new Malformed(badBatch("A batch is a JSON array of one or more messages."));
        }
        if ((long) items.size() * BATCH_MESSAGE_OVERHEAD > MAX_MESSAGE_BYTES) {
            throw new Malformed(tooLarge());
        }
        List<IotHubTelemetry> messages = new ArrayList<>();
        long total = 0;
        for (JsonNode item : items) {
            IotHubTelemetry message = batchItem(hub, device, item);
            total += size(message) + BATCH_MESSAGE_OVERHEAD + (long) BATCH_PROPERTY_OVERHEAD
                    * (message.systemProperties().size() + message.applicationProperties().size());
            if (total > MAX_MESSAGE_BYTES) {
                throw new Malformed(tooLarge());
            }
            messages.add(message);
        }
        return messages;
    }

    private static IotHubTelemetry batchItem(IotHubRef hub, Device device, JsonNode item) throws Malformed {
        if (!item.isObject() || item.get("body") == null || !item.get("body").isString()) {
            throw new Malformed(badBatch("Every message of a batch is an object with a string 'body'."));
        }
        JsonNode encoded = item.get("base64Encoded");
        if (encoded != null && !encoded.isBoolean()) {
            throw new Malformed(badBatch("A message's 'base64Encoded' is true or false."));
        }
        byte[] body;
        if (encoded == null || encoded.booleanValue()) {
            try {
                body = Base64.getDecoder().decode(item.get("body").asString());
            } catch (IllegalArgumentException e) {
                throw new Malformed(badBatch("A message's 'body' is not base64, and 'base64Encoded' is not false."));
            }
        } else {
            body = item.get("body").asString().getBytes(StandardCharsets.UTF_8);
        }
        Map<String, String> system = new HashMap<>();
        Map<String, String> application = new LinkedHashMap<>();
        JsonNode properties = item.get("properties");
        if (properties != null && !properties.isNull()) {
            if (!properties.isObject()) {
                throw new Malformed(badBatch("A message's 'properties' is an object of strings."));
            }
            for (Map.Entry<String, JsonNode> property : properties.properties()) {
                if (!property.getValue().isString()) {
                    throw new Malformed(badBatch("A message's 'properties' is an object of strings."));
                }
                property(property.getKey(), property.getValue().asString(), system, application);
            }
        }
        return telemetry(hub, device, body, system, application);
    }

    /**
     * Files a header or batch property under the system or application properties; anything else is ignored. An
     * application property outside the HTTPS character set is refused.
     */
    private static void property(String name, String value, Map<String, String> system,
                                 Map<String, String> application) throws Malformed {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.startsWith(APP_PREFIX) && lower.length() > APP_PREFIX.length()) {
            String appName = name.substring(APP_PREFIX.length());
            if (CREATION_TIME_PROPERTY.equalsIgnoreCase(appName)) {
                system.put(SYSTEM_HEADERS.get(CREATION_TIME_PROPERTY), value);
                return;
            }
            if (!HTTPS_PROPERTY.matcher(appName).matches() || !HTTPS_PROPERTY.matcher(value).matches()) {
                throw new Malformed(IotHubDataPlane.error(400, "ArgumentInvalid", "The application property '"
                        + appName + "' is invalid: over HTTPS, names and values hold only ASCII letters and digits"
                        + " and ! # $ % & ' * + - . ^ _ ` | ~."));
            }
            application.put(appName, value);
        } else if (SYSTEM_HEADERS.containsKey(lower)) {
            system.put(SYSTEM_HEADERS.get(lower), value);
        }
    }

    private static IotHubTelemetry telemetry(IotHubRef hub, Device device, byte[] body,
                                             Map<String, String> system, Map<String, String> application)
            throws Malformed {
        // Each message of a batch gets its own id. A request answered 500 is sent again whole, and its messages then
        // get new ids, so those routed before the failure are delivered twice, as a device's resend is.
        IotHubTelemetry message = new IotHubTelemetry(hub, device.deviceId(), device.generationId(), body, system,
                application, Instant.now(), UUID.randomUUID().toString());
        if (size(message) > MAX_MESSAGE_BYTES) {
            throw new Malformed(tooLarge());
        }
        return message;
    }

    /** A message's size as IoT Hub counts it: the body, and the names and values of its properties. */
    private static long size(IotHubTelemetry message) {
        long size = message.body().length;
        for (Map<String, String> properties : List.of(message.systemProperties(), message.applicationProperties())) {
            for (Map.Entry<String, String> property : properties.entrySet()) {
                size += utf8Length(property.getKey()) + utf8Length(property.getValue());
            }
        }
        return size;
    }

    /** {@code text}'s length in UTF-8, without encoding it. */
    private static long utf8Length(String text) {
        long length = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x80) {
                length++;
            } else if (c < 0x800) {
                length += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < text.length()
                    && Character.isLowSurrogate(text.charAt(i + 1))) {
                length += 4;
                i++;
            } else {
                length += 3;
            }
        }
        return length;
    }

    private static boolean isBatch(String contentType) {
        if (contentType == null) {
            return false;
        }
        int parameters = contentType.indexOf(';');
        return (parameters < 0 ? contentType : contentType.substring(0, parameters)).trim()
                .equalsIgnoreCase(BATCH_CONTENT_TYPE);
    }

    /** The body, or {@link #MAX_REQUEST_BYTES} and one more byte of it when it is longer. */
    private static byte[] read(InputStream stream) throws IOException {
        return stream == null ? new byte[0] : stream.readNBytes(MAX_REQUEST_BYTES + 1);
    }

    private static String header(AzureRequest req, String name) {
        return req.headers() == null ? null : req.headers().getHeaderString(name);
    }

    private static Response unauthorized() {
        return IotHubDataPlane.error(401, "IotHubUnauthorizedAccess", "The request is not authorized: sign it with"
                + " a shared access signature for the device, made with one of its keys.");
    }

    private static Response tooLarge() {
        return IotHubDataPlane.error(413, "MessageTooLarge", "A device-to-cloud message, or a batch of them, may be"
                + " at most 256 KB, counting the bodies and the properties' names and values.");
    }

    private static Response badBatch(String message) {
        return IotHubDataPlane.error(400, "ArgumentInvalid", message);
    }

    /** A request whose messages cannot be read; carries the answer. */
    private static final class Malformed extends Exception {
        private final transient Response response;

        Malformed(Response response) {
            super(null, null, false, false);
            this.response = response;
        }

        Response response() {
            return response;
        }
    }
}
