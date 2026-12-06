package io.floci.az.services.search;

import io.floci.az.services.search.SearchDocuments.Refused;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The secrets of a {@code customWebApi} vectorizer, as Learn's "Custom Web API vectorizer" page describes them: an
 * index read answers the sensitive query values of its {@code uri} ({@code sig}, {@code code}) and every
 * {@code httpHeaders} value as {@code <redacted>}, and an update may send {@code <redacted>} or
 * {@code <unchanged>} in their place to keep what is stored, for the same vectorizer (name and kind) and endpoint.
 * Unrecorded: the refusals' words are floci-az's.
 */
final class SearchVectorizerSecrets {

    static final String REDACTED = "<redacted>";
    static final String UNCHANGED = "<unchanged>";
    private static final String KIND = "customWebApi";
    private static final String PARAMETERS = "customWebApiParameters";
    /** The query values Learn names as sensitive. */
    private static final Set<String> SENSITIVE = Set.of("sig", "code");

    private SearchVectorizerSecrets() {
    }

    // ── Reading an index ─────────────────────────────────────────────────────

    /** A copy of the definition whose custom vectorizers' secrets read {@code <redacted>}; the stored one is kept. */
    static Map<String, Object> redacted(Map<String, Object> definition) {
        if (!(definition.get("vectorSearch") instanceof Map<?, ?> section)
                || !(section.get("vectorizers") instanceof List<?> vectorizers)
                || vectorizers.stream().noneMatch(SearchVectorizerSecrets::custom)) {
            return definition;
        }
        List<Object> shown = new ArrayList<>();
        for (Object vectorizer : vectorizers) {
            if (!custom(vectorizer) || !(((Map<?, ?>) vectorizer).get(PARAMETERS) instanceof Map<?, ?> parameters)) {
                shown.add(vectorizer);
                continue;
            }
            Map<String, Object> hidden = new LinkedHashMap<>(SearchVectors.cast(parameters));
            if (hidden.get("uri") instanceof String uri) {
                hidden.put("uri", redactedUri(uri));
            }
            if (hidden.get("httpHeaders") instanceof Map<?, ?> headers) {
                Map<String, Object> masked = new LinkedHashMap<>();
                headers.forEach((name, value) -> masked.put(String.valueOf(name), value == null ? null : REDACTED));
                hidden.put("httpHeaders", masked);
            }
            Map<String, Object> copy = new LinkedHashMap<>(SearchVectors.cast((Map<?, ?>) vectorizer));
            copy.put(PARAMETERS, hidden);
            shown.add(copy);
        }
        Map<String, Object> sectionCopy = new LinkedHashMap<>(SearchVectors.cast(section));
        sectionCopy.put("vectorizers", shown);
        Map<String, Object> copy = new LinkedHashMap<>(definition);
        copy.put("vectorSearch", sectionCopy);
        return copy;
    }

    /** The URI with the values of its sensitive query parameters replaced: {@code ?code=<redacted>}. */
    static String redactedUri(String uri) {
        int question = uri.indexOf('?');
        if (question < 0) {
            return uri;
        }
        int hash = uri.indexOf('#', question);
        String query = hash < 0 ? uri.substring(question + 1) : uri.substring(question + 1, hash);
        List<String> parts = new ArrayList<>();
        for (String part : query.split("&", -1)) {
            int equals = part.indexOf('=');
            String name = equals < 0 ? part : part.substring(0, equals);
            parts.add(equals >= 0 && SENSITIVE.contains(name.toLowerCase(Locale.ROOT)) ? name + "=" + REDACTED
                    : part);
        }
        return uri.substring(0, question + 1) + String.join("&", parts) + (hash < 0 ? "" : uri.substring(hash));
    }

    // ── Updating an index ────────────────────────────────────────────────────

    /**
     * The sent definition with each placeholder replaced by the secret stored for the same vectorizer and endpoint.
     * A placeholder with no such secret, on a new index or vectorizer or for another endpoint, is refused.
     */
    static Map<String, Object> resolved(Map<String, Object> sent, Map<String, Object> stored) {
        if (!(sent.get("vectorSearch") instanceof Map<?, ?> section)
                || !(section.get("vectorizers") instanceof List<?> vectorizers)
                || vectorizers.stream().noneMatch(SearchVectorizerSecrets::custom)) {
            return sent;
        }
        List<Object> resolved = new ArrayList<>();
        for (Object vectorizer : vectorizers) {
            if (!custom(vectorizer) || !(((Map<?, ?>) vectorizer).get(PARAMETERS) instanceof Map<?, ?> parameters)) {
                resolved.add(vectorizer);
                continue;
            }
            Map<String, Object> copy = new LinkedHashMap<>(SearchVectors.cast((Map<?, ?>) vectorizer));
            copy.put(PARAMETERS, resolvedParameters(String.valueOf(copy.get("name")), SearchVectors.cast(parameters),
                    storedParameters(stored, String.valueOf(copy.get("name")))));
            resolved.add(copy);
        }
        Map<String, Object> sectionCopy = new LinkedHashMap<>(SearchVectors.cast(section));
        sectionCopy.put("vectorizers", resolved);
        Map<String, Object> copy = new LinkedHashMap<>(sent);
        copy.put("vectorSearch", sectionCopy);
        return copy;
    }

    private static Map<String, Object> resolvedParameters(String name, Map<String, Object> sent,
                                                          Map<String, Object> stored) {
        Map<String, Object> parameters = new LinkedHashMap<>(sent);
        String storedUri = stored != null && stored.get("uri") instanceof String uri ? uri : null;
        if (sent.get("uri") instanceof String uri) {
            if (UNCHANGED.equals(uri)) {
                parameters.put("uri", require(storedUri, name, "uri"));
            } else if (placeholders(uri)) {
                if (storedUri == null || !sameEndpoint(uri, storedUri)) {
                    throw refuse(name, "uri");
                }
                parameters.put("uri", withStoredValues(uri, storedUri, name));
            }
        }
        if (sent.get("httpHeaders") instanceof Map<?, ?> headers) {
            Map<?, ?> storedHeaders = stored != null && stored.get("httpHeaders") instanceof Map<?, ?> map ? map
                    : Map.of();
            boolean sameEndpoint = storedUri != null && parameters.get("uri") instanceof String uri
                    && sameEndpoint(uri, storedUri);
            Map<String, Object> resolved = new LinkedHashMap<>();
            headers.forEach((header, value) -> {
                if (REDACTED.equals(value) || UNCHANGED.equals(value)) {
                    Object kept = sameEndpoint ? storedHeaders.get(header) : null;
                    if (!(kept instanceof String)) {
                        throw refuse(name, "httpHeaders." + header);
                    }
                    resolved.put(String.valueOf(header), kept);
                } else {
                    resolved.put(String.valueOf(header), value);
                }
            });
            parameters.put("httpHeaders", resolved);
        }
        return parameters;
    }

    /** The stored parameters of the custom vectorizer named {@code name}, or null when there is none. */
    private static Map<String, Object> storedParameters(Map<String, Object> stored, String name) {
        if (stored == null || !(stored.get("vectorSearch") instanceof Map<?, ?> section)
                || !(section.get("vectorizers") instanceof List<?> vectorizers)) {
            return null;
        }
        for (Object vectorizer : vectorizers) {
            if (custom(vectorizer) && name.equals(((Map<?, ?>) vectorizer).get("name"))
                    && ((Map<?, ?>) vectorizer).get(PARAMETERS) instanceof Map<?, ?> parameters) {
                return SearchVectors.cast(parameters);
            }
        }
        return null;
    }

    private static boolean placeholders(String uri) {
        return uri.contains("=" + REDACTED) || uri.contains("=" + UNCHANGED);
    }

    /** The sent URI with each placeholder query value replaced by the stored URI's value for that parameter. */
    private static String withStoredValues(String uri, String storedUri, String name) {
        Map<String, String> storedValues = new LinkedHashMap<>();
        for (String part : query(storedUri).split("&", -1)) {
            int equals = part.indexOf('=');
            if (equals > 0) {
                storedValues.put(part.substring(0, equals), part.substring(equals + 1));
            }
        }
        int question = uri.indexOf('?');
        List<String> parts = new ArrayList<>();
        for (String part : query(uri).split("&", -1)) {
            int equals = part.indexOf('=');
            String value = equals < 0 ? null : part.substring(equals + 1);
            if (REDACTED.equals(value) || UNCHANGED.equals(value)) {
                String key = part.substring(0, equals);
                parts.add(key + "=" + require(storedValues.get(key), name, "uri"));
            } else {
                parts.add(part);
            }
        }
        int hash = uri.indexOf('#', question);
        return uri.substring(0, question + 1) + String.join("&", parts) + (hash < 0 ? "" : uri.substring(hash));
    }

    private static String query(String uri) {
        int question = uri.indexOf('?');
        if (question < 0) {
            return "";
        }
        int hash = uri.indexOf('#', question);
        return hash < 0 ? uri.substring(question + 1) : uri.substring(question + 1, hash);
    }

    /** Whether two URIs address the same endpoint: scheme, host, port and path, whatever their queries. */
    private static boolean sameEndpoint(String one, String other) {
        int cut = one.indexOf('?');
        int otherCut = other.indexOf('?');
        try {
            URI a = URI.create(cut < 0 ? one : one.substring(0, cut));
            URI b = URI.create(otherCut < 0 ? other : other.substring(0, otherCut));
            return Objects.equals(lower(a.getScheme()), lower(b.getScheme()))
                    && Objects.equals(lower(a.getHost()), lower(b.getHost())) && a.getPort() == b.getPort()
                    && Objects.equals(a.getPath(), b.getPath());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String lower(String value) {
        return value == null ? null : value.toLowerCase(Locale.ROOT);
    }

    private static String require(String kept, String name, String property) {
        if (kept == null) {
            throw refuse(name, property);
        }
        return kept;
    }

    private static boolean custom(Object vectorizer) {
        return vectorizer instanceof Map<?, ?> map && KIND.equals(map.get("kind"));
    }

    private static Refused refuse(String name, String property) {
        return new Refused(SearchErrors.error(400, "InvalidRequestParameter", "The vectorizer '" + name + "' sends a "
                + REDACTED + " or " + UNCHANGED + " placeholder in '" + property + "', but there is no stored value"
                + " for the same vectorizer and endpoint to keep. Send the actual secret value.",
                "InvalidVectorizer", "The vectorizer '" + name + "' needs the actual value of '" + property + "'."));
    }
}
