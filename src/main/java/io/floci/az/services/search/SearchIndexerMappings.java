package io.floci.az.services.search;

import io.floci.az.core.JacksonConfig;
import io.floci.az.services.search.SearchErrors.Refused;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * An indexer's {@code fieldMappings} and {@code outputFieldMappings}: which source field or enrichment fills which
 * index field, through which mapping function. The functions and their parameters are the ones Learn documents
 * ("Field mappings and transformations"); their names, defaults and results follow that page.
 */
final class SearchIndexerMappings {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    static final String BASE64_ENCODE = "base64Encode";
    static final String BASE64_DECODE = "base64Decode";
    static final String URL_ENCODE = "urlEncode";
    static final String URL_DECODE = "urlDecode";
    static final String EXTRACT_TOKEN = "extractTokenAtPosition";
    static final String JSON_ARRAY_TO_STRINGS = "jsonArrayToStringCollection";
    static final String FIXED_LENGTH_ENCODE = "fixedLengthEncode";
    /** The mapping functions Learn documents. */
    static final Set<String> FUNCTIONS = Set.of(BASE64_ENCODE, BASE64_DECODE, URL_ENCODE, URL_DECODE, EXTRACT_TOKEN,
            JSON_ARRAY_TO_STRINGS, FIXED_LENGTH_ENCODE);
    private static final Pattern TRAILING_PADDING = Pattern.compile("=+$");

    /** A value a mapping function cannot take: the item fails with this message. */
    static final class MappingFailed extends RuntimeException {

        MappingFailed(String message) {
            super(message, null, false, false);
        }
    }

    private SearchIndexerMappings() {
    }

    /**
     * A field mapping as stored and answered: {@code sourceFieldName}, {@code targetFieldName} (the source when
     * none is sent, as recorded) and {@code mappingFunction} ({@code null} when none is sent, as recorded).
     */
    static Map<String, Object> normalise(Object sent, boolean output) {
        Map<String, Object> mapping = SearchJson.map(sent);
        if (!(mapping.get("sourceFieldName") instanceof String source) || source.isBlank()) {
            throw SearchDataSources.refuse("Each field mapping needs a 'sourceFieldName'.");
        }
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put("sourceFieldName", source);
        Object target = mapping.get("targetFieldName");
        stored.put("targetFieldName", target instanceof String text && !text.isBlank() ? text
                : output ? lastSegment(source) : source);
        Map<String, Object> function = SearchJson.object(mapping, "mappingFunction");
        if (function != null) {
            if (!(function.get("name") instanceof String name) || !FUNCTIONS.contains(name)) {
                throw SearchDataSources.refuse("The field mapping function '" + function.get("name")
                        + "' is not known. Use one of " + String.join(", ", FUNCTIONS.stream().sorted().toList())
                        + ".");
            }
            Map<String, Object> normalised = new LinkedHashMap<>();
            normalised.put("name", name);
            normalised.put("parameters", function.get("parameters"));
            function = normalised;
        }
        stored.put("mappingFunction", function);
        return stored;
    }

    private static String lastSegment(String path) {
        String[] parts = path.split("/");
        for (int i = parts.length - 1; i >= 0; i--) {
            if (!parts[i].isEmpty() && !"*".equals(parts[i])) {
                return parts[i];
            }
        }
        return path;
    }

    /** {@code value} through a mapping's function, or as it is when the mapping has none. */
    static Object apply(Map<String, Object> mapping, Object value) {
        if (!(mapping.get("mappingFunction") instanceof Map<?, ?> function) || value == null) {
            return value;
        }
        Map<String, Object> parameters = SearchJson.map(function.get("parameters"));
        String name = String.valueOf(function.get("name"));
        if (value instanceof List<?> list && !JSON_ARRAY_TO_STRINGS.equals(name)) {
            List<Object> each = new ArrayList<>();
            for (Object element : list) {
                each.add(element == null ? null : function(name, parameters, element));
            }
            return each;
        }
        return function(name, parameters, value);
    }

    /** A URL-decoded value; a malformed escape ({@code 100%}) fails the item, not the run. */
    private static String urlDecode(String text) {
        try {
            return URLDecoder.decode(text, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new MappingFailed("The value '" + text + "' cannot be URL-decoded: " + e.getMessage());
        }
    }

    private static Object function(String name, Map<String, Object> parameters, Object value) {
        String text = value instanceof String string ? string : String.valueOf(value);
        return switch (name) {
            case BASE64_ENCODE -> base64Encode(text, !Boolean.FALSE.equals(parameters.get(
                    "useHttpServerUtilityUrlTokenEncode")));
            case BASE64_DECODE -> base64Decode(text, !Boolean.FALSE.equals(parameters.get(
                    "useHttpServerUtilityUrlTokenDecode")));
            case URL_ENCODE -> URLEncoder.encode(text, StandardCharsets.UTF_8);
            case URL_DECODE -> urlDecode(text);
            case EXTRACT_TOKEN -> extractToken(text, parameters);
            case JSON_ARRAY_TO_STRINGS -> jsonArrayToStrings(value);
            case FIXED_LENGTH_ENCODE -> fixedLengthEncode(text);
            default -> value;
        };
    }

    /**
     * Base 64 of the UTF-8 bytes. With {@code useHttpServerUtilityUrlTokenEncode} (the default), as .NET's
     * {@code HttpServerUtility.UrlTokenEncode} writes it: URL-safe, the padding replaced by its count as a digit, so
     * the result is a valid document key.
     */
    static String base64Encode(String text, boolean urlToken) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (!urlToken) {
            return Base64.getUrlEncoder().encodeToString(bytes);
        }
        if (bytes.length == 0) {
            return "";
        }
        String encoded = Base64.getUrlEncoder().encodeToString(bytes);
        String unpadded = TRAILING_PADDING.matcher(encoded).replaceAll("");
        return unpadded + (encoded.length() - unpadded.length());
    }

    static String base64Decode(String text, boolean urlToken) {
        try {
            if (!urlToken) {
                return new String(Base64.getUrlDecoder().decode(text.replace('+', '-').replace('/', '_')),
                        StandardCharsets.UTF_8);
            }
            if (text.isEmpty()) {
                return "";
            }
            int padding = Character.digit(text.charAt(text.length() - 1), 10);
            if (padding < 0 || padding > 2) {
                throw new MappingFailed("The value '" + text + "' is not URL token encoded base 64.");
            }
            String body = text.substring(0, text.length() - 1) + "=".repeat(padding);
            return new String(Base64.getUrlDecoder().decode(body), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new MappingFailed("The value '" + text + "' is not valid base 64.");
        }
    }

    /** The token at {@code position} (from 0) after splitting on {@code delimiter}; null when there is none. */
    private static Object extractToken(String text, Map<String, Object> parameters) {
        if (!(parameters.get("delimiter") instanceof String delimiter) || delimiter.isEmpty()
                || !(parameters.get("position") instanceof Number position)) {
            throw new MappingFailed("extractTokenAtPosition needs a 'delimiter' and a 'position'.");
        }
        String[] tokens = text.split(Pattern.quote(delimiter), -1);
        int at = position.intValue();
        return at >= 0 && at < tokens.length ? tokens[at] : null;
    }

    /** A JSON array of strings, sent as a string, as a collection; a collection stays as it is. */
    private static Object jsonArrayToStrings(Object value) {
        if (value instanceof List<?> list) {
            return list.stream().map(element -> element == null ? null : String.valueOf(element)).toList();
        }
        try {
            Object parsed = MAPPER.readValue(String.valueOf(value), Object.class);
            if (parsed instanceof List<?> list) {
                return list.stream().map(element -> element == null ? null : String.valueOf(element)).toList();
            }
        } catch (JacksonException e) {
            // Refused below.
        }
        throw new MappingFailed("The value '" + value + "' is not a JSON array.");
    }

    /**
     * A fixed-length key for a value of any length: Learn names no algorithm, so floci-az's is the URL token base 64
     * of the value's SHA-256.
     */
    private static String fixedLengthEncode(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return TRAILING_PADDING.matcher(Base64.getUrlEncoder().encodeToString(digest)).replaceAll("");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
