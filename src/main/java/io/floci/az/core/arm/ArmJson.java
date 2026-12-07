package io.floci.az.core.arm;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.JacksonConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;

/** JSON request-body helpers shared by ARM-style handlers. */
public final class ArmJson {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** A reader that also refuses anything after the body's JSON value: {@code {"a": 1} x}. */
    private static final ObjectReader STRICT_READER = MAPPER.readerFor(Map.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private ArmJson() {
    }

    /** Signals an unparseable request body; map to an ARM {@code 400 InvalidRequestContent}. */
    public static final class InvalidBodyException extends RuntimeException {
        public InvalidBodyException(Throwable cause) {
            super(cause);
        }
    }

    /**
     * Parses the body, degrading to an immutable empty map when the body is missing or
     * malformed, the historical tolerant behavior of the ARM-plane handlers. The JSON literal
     * {@code null} is the one exception: it parses to no map at all, so it throws
     * {@link InvalidBodyException} as {@link #parseBodyStrict} does, rather than reach a caller as null.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseBodyLenient(AzureRequest req) {
        InputStream body = req.bodyStream();
        Map<String, Object> parsed;
        try {
            if (body == null || body.available() == 0) {
                return Map.of();
            }
            parsed = MAPPER.readValue(body, Map.class);
        } catch (JacksonException | IOException e) {
            return Map.of();
        }
        if (parsed == null) {
            throw new InvalidBodyException(new IOException(NULL_BODY));
        }
        return parsed;
    }

    /**
     * Parses the body, degrading to a fresh mutable map when the body is missing or
     * malformed — for handlers that mutate the parsed map in place.
     */
    public static Map<String, Object> parseBodyMutable(AzureRequest req) {
        InputStream body = req.bodyStream();
        if (body == null) {
            return new LinkedHashMap<>();
        }
        try {
            return MAPPER.readValue(body, new TypeReference<>() {});
        } catch (JacksonException e) {
            return new LinkedHashMap<>();
        }
    }

    /** The message of the {@link InvalidBodyException} for a body that is the JSON literal {@code null}. */
    public static final String NULL_BODY = "The request body is the JSON literal null.";

    /** The most a strictly parsed body may hold; past it the body is refused unread, as the document batches are. */
    public static final int MAX_STRICT_BODY_BYTES = 16 * 1024 * 1024;

    /** The message of the {@link InvalidBodyException} for a body larger than {@link #MAX_STRICT_BODY_BYTES}. */
    public static final String TOO_LARGE = "The request body is larger than " + MAX_STRICT_BODY_BYTES + " bytes.";

    /**
     * Parses the body strictly: an absent body yields an empty map; a malformed one, one with anything after its
     * JSON value, and one larger than {@link #MAX_STRICT_BODY_BYTES} throw {@link InvalidBodyException} (real ARM
     * answers {@code 400 InvalidRequestContent}).
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseBodyStrict(AzureRequest req) {
        InputStream body = req.bodyStream();
        byte[] bytes;
        try {
            bytes = body == null ? new byte[0] : body.readNBytes(MAX_STRICT_BODY_BYTES + 1);
        } catch (IOException e) {
            throw new InvalidBodyException(e);
        }
        if (bytes.length > MAX_STRICT_BODY_BYTES) {
            throw new InvalidBodyException(new IOException(TOO_LARGE));
        }
        if (bytes.length == 0) {
            return Map.of();
        }
        Map<String, Object> parsed;
        try {
            parsed = STRICT_READER.readValue(bytes);
        } catch (JacksonException e) {
            throw new InvalidBodyException(e);
        }
        if (parsed == null) {
            // The JSON literal null parses to no map at all, which is not an object either.
            throw new InvalidBodyException(new IOException(NULL_BODY));
        }
        return parsed;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> cast(Object value) {
        return value instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    public static String string(Map<String, Object> map, String key, String defaultValue) {
        Object v = map.get(key);
        return v instanceof String s ? s : defaultValue;
    }
}
