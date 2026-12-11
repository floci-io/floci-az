package io.floci.az.services.iothub.routing;

import io.floci.az.core.JacksonConfig;
import io.floci.az.services.iothub.mqtt.IotHubTelemetry;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * A device-to-cloud message as a route condition reads it: its system properties by their routing keyword
 * ({@code $contentType}, {@code $connectionDeviceId}, ...), its application properties, and its body when the body
 * can be queried. Names are matched ignoring case: "IoT Hub device-to-cloud messaging isn't case-sensitive" (Learn,
 * routing query syntax).
 */
public final class RoutingMessage {

    /** Reads one JSON document: a body with anything after its first value is not JSON, and is not queried. */
    private static final ObjectReader JSON = JacksonConfig.jsonMapper().reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /**
     * The MQTT property bag's system keys ({@code $.ct}, ...), as the Azure IoT C SDK names them, by the routing
     * keyword Learn's message format page gives the property. The HTTPS endpoint files its headers under the same
     * keys. A key outside the list keeps its own name.
     */
    private static final Map<String, String> BAG_KEYWORDS = Map.of(
            "ct", "contentType",
            "ce", "contentEncoding",
            "mid", "messageId",
            "cid", "correlationId",
            "uid", "userId",
            "ctime", "creation-time-utc");

    /**
     * How the device authenticated, as IoT Hub stamps it: floci-az accepts devices' own SAS tokens only, so always
     * the same.
     */
    static final String DEVICE_SAS_AUTH_METHOD =
            "{\"scope\":\"device\",\"type\":\"sas\",\"issuer\":\"iothub\",\"acceptingIpFilterRule\":null}";

    /** "The contentEncoding system property must be one of the UTF encoding values" (Learn, routing query syntax). */
    private static final Set<String> BODY_ENCODINGS = Set.of("utf-8", "utf-16", "utf-32");
    private static final String BODY_CONTENT_TYPE = "application/json";

    /**
     * How many characters the string functions may build while every route is evaluated against one message: 16
     * times a message's limit, ample for real conditions, and a bound on what a hub's 100 routes can allocate.
     */
    static final long STRING_BUDGET = 16L * 256 * 1024;

    private final Map<String, String> system = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private final Map<String, String> application = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private final byte[] body;
    private Optional<JsonNode> parsedBody;
    private long stringBudget = STRING_BUDGET;

    RoutingMessage(Map<String, String> systemProperties, Map<String, String> applicationProperties, byte[] body) {
        this.system.putAll(systemProperties);
        this.application.putAll(applicationProperties);
        this.body = body;
    }

    /**
     * {@code telemetry} with the properties IoT Hub stamps on every message: the device ID, the generation ID of the
     * device that sent it, how it authenticated, and the enqueued time.
     */
    public static RoutingMessage of(IotHubTelemetry telemetry) {
        Map<String, String> system = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        telemetry.systemProperties().forEach((key, value) -> system.put(BAG_KEYWORDS.getOrDefault(key, key), value));
        system.put("connectionDeviceId", telemetry.deviceId());
        if (telemetry.generationId() != null) {
            system.put("connectionDeviceGenerationId", telemetry.generationId());
        }
        system.put("connectionAuthMethod", DEVICE_SAS_AUTH_METHOD);
        system.put("enqueuedTime", telemetry.enqueuedTime().toString());
        return new RoutingMessage(system, telemetry.applicationProperties(), telemetry.body());
    }

    /**
     * Every system property by its routing keyword, without the {@code $}: those the device sent and those the hub
     * stamps, in the order of their names.
     */
    public Map<String, String> systemProperties() {
        return Collections.unmodifiableMap(system);
    }

    /** The system property named by its routing keyword, without the {@code $}; null when the message has none. */
    String systemProperty(String keyword) {
        return system.get(keyword);
    }

    /**
     * Takes {@code chars} from the message's string budget; false, and nothing taken, when too few are left, and the
     * function building the string answers undefined.
     */
    boolean spend(long chars) {
        if (chars > stringBudget) {
            return false;
        }
        stringBudget -= chars;
        return true;
    }

    /** The application property {@code name}; null when the message has none. */
    String applicationProperty(String name) {
        return application.get(name);
    }

    /**
     * The body as JSON, when it can be queried: "The contentType system property must be application/JSON" and the
     * encoding a UTF one; "If these system properties aren't specified, IoT Hub doesn't evaluate the query expression
     * on the message body." A body that is not JSON is not queried either.
     */
    Optional<JsonNode> body() {
        if (parsedBody == null) {
            parsedBody = parseBody();
        }
        return parsedBody;
    }

    private Optional<JsonNode> parseBody() {
        String type = system.get("contentType");
        String encoding = system.get("contentEncoding");
        if (type == null || encoding == null || body == null) {
            return Optional.empty();
        }
        int parameters = type.indexOf(';');
        String mediaType = (parameters < 0 ? type : type.substring(0, parameters)).trim();
        String charset = encoding.trim().toLowerCase(Locale.ROOT);
        if (!BODY_CONTENT_TYPE.equalsIgnoreCase(mediaType) || !BODY_ENCODINGS.contains(charset)) {
            return Optional.empty();
        }
        try {
            Charset decoding = "utf-8".equals(charset) ? StandardCharsets.UTF_8 : Charset.forName(charset);
            // Strict: bytes that are not valid in the encoding make the body not JSON, rather than becoming U+FFFD.
            String text = decoding.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(body))
                    .toString();
            JsonNode node = JSON.readTree(text);
            return node == null || node.isMissingNode() ? Optional.empty() : Optional.of(node);
        } catch (JacksonException | CharacterCodingException e) {
            return Optional.empty();
        }
    }
}
