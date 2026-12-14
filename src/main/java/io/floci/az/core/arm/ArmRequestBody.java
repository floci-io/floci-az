package io.floci.az.core.arm;

import io.floci.az.core.JacksonConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;

/**
 * The buffered body of a write request inside the {@link ArmRequestGate}, read once so that a rule can
 * inspect or amend it before the handler reads it again. {@link #json()} parses lazily and answers null
 * for a body that is not a JSON object, which the handler then rejects itself. It reads only the first JSON value, and
 * {@link #replace} keeps whatever followed that value, so a handler sees the same body whether or not a rule rewrote
 * it. A UTF-16 or UTF-32 body is rewritten as UTF-8, which the handlers detect the same way.
 */
public final class ArmRequestBody {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static final Charset UTF_32BE = Charset.forName("UTF-32BE");
    private static final Charset UTF_32LE = Charset.forName("UTF-32LE");

    private byte[] bytes;
    /** Where the first JSON value ends in {@link #bytes}, or -1 when that is not known as a byte index. */
    private int valueEnd = -1;
    /** The value was read from UTF-16 or UTF-32 text, whose parser counts characters rather than bytes. */
    private boolean readAsText;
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
                    long end = parser.currentLocation().getByteOffset();
                    valueEnd = end < 0 ? -1 : (int) end;
                    readAsText = end < 0;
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
        if (valueEnd >= 0) {
            byte[] rewritten = Arrays.copyOf(value, value.length + bytes.length - valueEnd);
            System.arraycopy(bytes, valueEnd, rewritten, value.length, bytes.length - valueEnd);
            bytes = rewritten;
        } else if (readAsText) {
            byte[] after = textAfterValue().getBytes(StandardCharsets.UTF_8);
            bytes = Arrays.copyOf(value, value.length + after.length);
            System.arraycopy(after, 0, bytes, value.length, after.length);
        } else {
            bytes = value;
        }
        valueEnd = value.length;
        readAsText = false;
        parsed = content;
        parseAttempted = true;
    }

    /**
     * What follows the first JSON value of a UTF-16 or UTF-32 body. Jackson's parser for those counts characters, so
     * the body is decoded in the encoding Jackson detects (RFC 4627: a byte order mark, else where the first bytes are
     * zero) and read again as text, whose character offsets index the decoded string.
     */
    private String textAfterValue() {
        int bom = 0;
        Charset charset;
        if (startsWith(0x00, 0x00, 0xFE, 0xFF)) {
            charset = UTF_32BE;
            bom = 4;
        } else if (startsWith(0xFF, 0xFE, 0x00, 0x00)) {
            charset = UTF_32LE;
            bom = 4;
        } else if (startsWith(0xFE, 0xFF)) {
            charset = StandardCharsets.UTF_16BE;
            bom = 2;
        } else if (startsWith(0xFF, 0xFE)) {
            charset = StandardCharsets.UTF_16LE;
            bom = 2;
        } else if (startsWith(0x00, 0x00, 0x00)) {
            charset = UTF_32BE;
        } else if (bytes.length >= 4 && bytes[1] == 0 && bytes[2] == 0 && bytes[3] == 0) {
            charset = UTF_32LE;
        } else if (startsWith(0x00)) {
            charset = StandardCharsets.UTF_16BE;
        } else {
            charset = StandardCharsets.UTF_16LE;
        }
        String text = new String(bytes, bom, bytes.length - bom, charset);
        try (JsonParser parser = MAPPER.createParser(text)) {
            MAPPER.readValue(parser, Object.class);
            return text.substring((int) parser.currentLocation().getCharOffset());
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read again a request body that parsed once", e);
        }
    }

    private boolean startsWith(int... prefix) {
        if (bytes.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if ((bytes[i] & 0xFF) != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    /** A fresh stream over the current bytes. */
    public InputStream stream() {
        return new ByteArrayInputStream(bytes);
    }
}
