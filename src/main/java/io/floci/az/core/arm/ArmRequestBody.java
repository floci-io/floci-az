package io.floci.az.core.arm;

import io.floci.az.core.JacksonConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.Map;

/**
 * The buffered body of a write request inside the {@link ArmRequestGate}, read once so that a rule can
 * inspect or amend it before the handler reads it again. {@link #json()} parses lazily and answers null
 * for a body that is not a JSON object, which the handler then rejects itself. It reads only the first JSON value, and
 * {@link #replace} keeps whatever followed that value, so a handler sees the same body whether or not a rule rewrote
 * it.
 */
public final class ArmRequestBody {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private byte[] bytes;
    private byte[] trailing = new byte[0];
    private Map<String, Object> parsed;
    private boolean parseAttempted;

    private ArmRequestBody(byte[] bytes) {
        this.bytes = bytes;
    }

    /** Drains {@code stream} (null stands for an empty body) into a new body. */
    public static ArmRequestBody read(InputStream stream) {
        try {
            return new ArmRequestBody(stream == null ? new byte[0] : stream.readAllBytes());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A body holding {@code content} serialised as JSON. */
    public static ArmRequestBody of(Map<String, Object> content) {
        ArmRequestBody body = new ArmRequestBody(new byte[0]);
        body.replace(content);
        return body;
    }

    public byte[] bytes() {
        return bytes;
    }

    public boolean isEmpty() {
        return bytes.length == 0;
    }

    /** The body as a JSON object, or null when it is empty or not a JSON object. */
    @SuppressWarnings("unchecked")
    public synchronized Map<String, Object> json() {
        if (!parseAttempted) {
            parseAttempted = true;
            if (bytes.length > 0) {
                try (JsonParser parser = MAPPER.createParser(bytes)) {
                    Object value = MAPPER.readValue(parser, Object.class);
                    parsed = value instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
                    trailing = Arrays.copyOfRange(bytes, (int) parser.currentLocation().getByteOffset(), bytes.length);
                } catch (JacksonException e) {
                    parsed = null;
                }
            }
        }
        return parsed;
    }

    /**
     * Replaces the body's JSON value with {@code content}, which the handler then reads instead of the original. Any
     * content that followed the original value is kept after it, so a handler that refuses such a body refuses it
     * whether or not a rule rewrote it.
     */
    public synchronized void replace(Map<String, Object> content) {
        json();
        byte[] value;
        try {
            value = MAPPER.writeValueAsBytes(content);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not serialize the replacement request body", e);
        }
        bytes = Arrays.copyOf(value, value.length + trailing.length);
        System.arraycopy(trailing, 0, bytes, value.length, trailing.length);
        parsed = content;
        parseAttempted = true;
    }

    /** A fresh stream over the current bytes. */
    public InputStream stream() {
        return new ByteArrayInputStream(bytes);
    }
}
