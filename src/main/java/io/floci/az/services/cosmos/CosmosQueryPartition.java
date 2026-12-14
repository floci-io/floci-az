package io.floci.az.services.cosmos;

import io.floci.az.core.JacksonConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** Logical partition scope applied before SQL evaluation, including aggregates and paging. */
final class CosmosQueryPartition {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private CosmosQueryPartition() {}

    static boolean samePartition(Map<String, Object> before, Map<String, Object> after,
            Map<String, Object> container) {
        JsonNode original = MAPPER.valueToTree(before);
        JsonNode updated = MAPPER.valueToTree(after);
        JsonNode paths = MAPPER.valueToTree(container).path("partitionKey").path("paths");
        for (JsonNode path : paths) {
            JsonNode left = original.at(path.asString());
            JsonNode right = updated.at(path.asString());
            if (left.isNumber() && right.isNumber()) {
                if (left.decimalValue().compareTo(right.decimalValue()) != 0) {
                    return false;
                }
            } else if (!left.equals(right)) {
                return false;
            }
        }
        return true;
    }

    /**
     * The {@code x-ms-documentdb-partitionkey} value an SDK sends for {@code document}: the value at each of the
     * container's partition key paths, with {@code {}} (undefined) for a path the document does not have.
     * {@code null} when the container declares no path.
     *
     * @throws IllegalArgumentException when a path holds an object or an array: a partition key value is a JSON
     *                                  scalar, and a present {@code {}} would read as the undefined marker
     */
    static String headerFor(Map<String, Object> document, Map<String, Object> container) {
        JsonNode paths = MAPPER.valueToTree(container).path("partitionKey").path("paths");
        if (!paths.isArray() || paths.isEmpty()) {
            return null;
        }
        JsonNode item = MAPPER.valueToTree(document);
        ArrayNode values = MAPPER.createArrayNode();
        for (JsonNode path : paths) {
            JsonNode value = item.at(path.asString());
            if (value.isContainer()) {
                throw new IllegalArgumentException("Invalid partition key value");
            }
            values.add(value.isMissingNode() ? MAPPER.createObjectNode() : value);
        }
        return values.toString();
    }

    /**
     * The partition segment of an item's storage key: every value of {@code header}, typed, with numbers by value,
     * so it tells apart exactly the partitions {@link #parse} tells apart: {@code "1"} and {@code 1}, {@code null},
     * {@code ""} and undefined ({@code {}}) are different partitions, {@code 1} and {@code 1.0} the same one. It
     * starts with {@code '~'}, which the segments stored before it (base64url, or {@code "_"}) never contain.
     *
     * @throws IllegalArgumentException as {@link #parse} does for an invalid header
     */
    static String storageSegment(String header, Map<String, Object> container) {
        StringBuilder canonical = new StringBuilder();
        for (JsonNode value : values(header, container)) {
            String tagged;
            if (value.isObject()) {
                tagged = "u";
            } else if (value.isNull()) {
                tagged = "z";
            } else if (value.isBoolean()) {
                tagged = value.booleanValue() ? "t" : "f";
            } else if (value.isNumber()) {
                tagged = "n" + value.decimalValue().stripTrailingZeros();
            } else {
                tagged = "s" + value.asString();
            }
            // Each value is a JSON string in a JSON array, so no value can run into the next.
            canonical.append(canonical.isEmpty() ? "[" : ",").append(MAPPER.writeValueAsString(tagged));
        }
        canonical.append(']');
        return "~" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(canonical.toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * The first value of {@code header}, as {@link #parse} reads it, for finding items stored under a key built
     * from that value alone.
     *
     * @throws IllegalArgumentException as {@link #parse} does for an invalid header
     */
    static JsonNode firstValue(String header, Map<String, Object> container) {
        return values(header, container).get(0);
    }

    static Predicate<Map<String, Object>> parse(String header, Map<String, Object> container) {
        if (header == null) {
            return document -> true;
        }
        JsonNode values = values(header, container);
        JsonNode paths = MAPPER.valueToTree(container).path("partitionKey").path("paths");
        List<String> pointers = MAPPER.convertValue(paths,
                MAPPER.getTypeFactory().constructCollectionType(List.class, String.class));
        return document -> {
            JsonNode item = MAPPER.valueToTree(document);
            for (int i = 0; i < pointers.size(); i++) {
                JsonNode actual = item.at(pointers.get(i));
                JsonNode expected = values.get(i);
                boolean matches;
                if (expected.isObject()) {
                    matches = actual.isMissingNode();
                } else if (actual.isNumber() && expected.isNumber()) {
                    matches = actual.decimalValue().compareTo(expected.decimalValue()) == 0;
                } else {
                    matches = actual.equals(expected);
                }
                if (!matches) {
                    return false;
                }
            }
            return true;
        };
    }

    /** The values of {@code header}: one scalar or {@code {}} for each of the container's paths. */
    private static JsonNode values(String header, Map<String, Object> container) {
        if (header == null) {
            throw new IllegalArgumentException("Partition key must contain one value for each configured path");
        }
        final JsonNode values;
        try {
            values = MAPPER.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(header);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Invalid x-ms-documentdb-partitionkey JSON", e);
        }
        JsonNode paths = MAPPER.valueToTree(container).path("partitionKey").path("paths");
        if (values == null || !values.isArray() || values.isEmpty() || values.size() != paths.size()) {
            throw new IllegalArgumentException("Partition key must contain one value for each configured path");
        }
        for (JsonNode value : values) {
            if (!(value.isValueNode() || (value.isObject() && value.isEmpty()))) {
                throw new IllegalArgumentException("Invalid partition key value");
            }
        }
        return values;
    }
}
