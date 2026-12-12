package io.floci.az.services.blob;

import io.floci.az.core.AzureErrorResponse;
import io.floci.az.core.AzureRequest;

import java.nio.charset.StandardCharsets;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The rules Learn's "Setting and retrieving properties and metadata for Blob service resources" page gives for a
 * container's user metadata: each name is a C# identifier, names are case-insensitive but keep the case they were
 * written in, a name may appear once, and all pairs together take at most 8 KiB.
 */
final class ContainerMetadata {

    private static final String HEADER_PREFIX = "x-ms-meta-";
    /** The ASCII form of a C# identifier: what an HTTP header name can carry of it. */
    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final int MAX_BYTES = 8 * 1024;

    private ContainerMetadata() {
    }

    /** Every {@code x-ms-meta-*} header of the request as a name-value pair, one per value, the name as sent. */
    static List<Map.Entry<String, String>> fromHeaders(AzureRequest request) {
        List<Map.Entry<String, String>> entries = new ArrayList<>();
        request.headers().getRequestHeaders().forEach((header, values) -> {
            if (!header.toLowerCase(Locale.ROOT).startsWith(HEADER_PREFIX)) {
                return;
            }
            String name = header.substring(HEADER_PREFIX.length());
            values.forEach(value -> entries.add(new AbstractMap.SimpleImmutableEntry<>(name, value)));
        });
        return entries;
    }

    /** The pairs as a map, in the order given; call {@link #refusal} first, which refuses a repeated name. */
    static Map<String, String> toMap(List<Map.Entry<String, String>> entries) {
        Map<String, String> metadata = new LinkedHashMap<>();
        entries.forEach(entry -> metadata.put(entry.getKey(), entry.getValue()));
        return metadata;
    }

    /**
     * Why Azure refuses these pairs, or empty when it takes them: an empty name ({@code EmptyMetadataKey}), a name
     * that is no C# identifier or appears twice in any case ({@code InvalidMetadata}), or more than 8 KiB of names
     * and values ({@code MetadataTooLarge}). All three are {@code 400}.
     */
    static Optional<AzureErrorResponse> refusal(List<Map.Entry<String, String>> entries) {
        Set<String> seen = new HashSet<>();
        int bytes = 0;
        for (Map.Entry<String, String> entry : entries) {
            String name = entry.getKey();
            if (name.isEmpty()) {
                return Optional.of(new AzureErrorResponse("EmptyMetadataKey",
                        "The key for one of the metadata key-value pairs is empty."));
            }
            if (!NAME.matcher(name).matches() || !seen.add(name.toLowerCase(Locale.ROOT))) {
                return Optional.of(invalidMetadata());
            }
            bytes += utf8Length(name) + utf8Length(entry.getValue());
        }
        if (bytes > MAX_BYTES) {
            return Optional.of(new AzureErrorResponse("MetadataTooLarge",
                    "The size of the specified metadata exceeds the maximum size permitted."));
        }
        return Optional.empty();
    }

    private static AzureErrorResponse invalidMetadata() {
        return new AzureErrorResponse("InvalidMetadata",
                "The metadata specified is invalid. It has characters that are not permitted.");
    }

    private static int utf8Length(String value) {
        if (value == null) {
            return 0;
        }
        return value.getBytes(StandardCharsets.UTF_8).length;
    }
}
