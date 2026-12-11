package io.floci.az.services.search;

import io.floci.az.core.AzureRequest;
import jakarta.ws.rs.core.Response;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * What the named resources of a service (indexes, aliases, synonym maps, data sources, indexers, skillsets) share
 * in how they are listed, created and deleted: the {@code $select} of a listing, the {@code Location} of a created
 * one, and the {@code If-Match} and {@code If-None-Match} conditions.
 */
final class SearchEntities {

    private static final String CONTEXT = "@odata.context";

    private SearchEntities() {
    }

    // ── Listings ─────────────────────────────────────────────────────────────

    /** The {@code $select} of a listing: empty for every property, else the property names it lists. */
    static Optional<List<String>> select(AzureRequest req) {
        String select = req.queryParams().get("$select");
        if (select == null || select.isBlank() || "*".equals(select.trim())) {
            return Optional.empty();
        }
        List<String> properties = Arrays.stream(select.split(",")).map(String::trim)
                .filter(property -> !property.isEmpty()).toList();
        return properties.contains("*") ? Optional.empty() : Optional.of(properties);
    }

    /**
     * {@code 200} with the listing of a collection: each resource whole, or with only the properties {@code select}
     * names, and an {@code @odata.context} that names them.
     *
     * @param collection the collection's path segment: {@code indexes}
     * @param resources  each resource as a {@code GET} answers it, in the listing's order; each is projected as it
     *                   comes, so a narrow {@code $select} keeps only what it names
     */
    static Response listing(String serviceUrl, String collection, Optional<List<String>> select,
                            Stream<Map<String, Object>> resources) {
        List<Map<String, Object>> value = resources.map(full -> select.map(properties -> chosen(full, properties))
                .orElse(full)).toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(CONTEXT, serviceUrl + "/$metadata#" + collection
                + select.map(properties -> "(" + String.join(",", properties) + ")").orElse(""));
        body.put("value", value);
        return SearchErrors.json(200, body).build();
    }

    private static Map<String, Object> chosen(Map<String, Object> full, List<String> properties) {
        Map<String, Object> chosen = new LinkedHashMap<>();
        for (String property : properties) {
            if (full.containsKey(property)) {
                chosen.put(property, full.get(property));
            }
        }
        return chosen;
    }

    // ── Creation ─────────────────────────────────────────────────────────────

    /** The {@code Location} of a created resource, which, as Azure's, carries the api-version of the request. */
    static String location(String serviceUrl, String collection, String name, String apiVersion) {
        String location = serviceUrl + "/" + collection + "('" + name + "')";
        if (apiVersion != null) {
            location += "?api-version=" + URLEncoder.encode(apiVersion, StandardCharsets.UTF_8);
        }
        return location;
    }

    // ── Conditions ───────────────────────────────────────────────────────────

    /**
     * Whether {@code If-Match} or {@code If-None-Match} rules the request out for a resource with {@code etag}, or for
     * one that does not exist when it is empty.
     */
    static boolean conditionsFail(AzureRequest req, Optional<String> etag) {
        String ifMatch = req.headers().getHeaderString("If-Match");
        if (ifMatch != null && etag.filter(tag -> matches(ifMatch, tag)).isEmpty()) {
            return true;
        }
        String ifNoneMatch = req.headers().getHeaderString("If-None-Match");
        return ifNoneMatch != null && etag.filter(tag -> matches(ifNoneMatch, tag)).isPresent();
    }

    /**
     * Why a delete of a resource with {@code etag} cannot go ahead, or empty when it can. A resource that does not
     * exist is {@code notFound}, unless the request carries {@code If-Match}, which no missing resource can meet:
     * Azure answers {@code 412} then, even for {@code *}.
     */
    static Optional<Response> refuseDelete(AzureRequest req, Optional<String> etag, Supplier<Response> notFound) {
        if (etag.isEmpty() && req.headers().getHeaderString("If-Match") == null) {
            return Optional.of(notFound.get());
        }
        if (conditionsFail(req, etag)) {
            return Optional.of(SearchErrors.preconditionFailed());
        }
        return Optional.empty();
    }

    /** Whether a condition header names {@code etag}: {@code *}, or the tag itself, quoted, weak or bare. */
    private static boolean matches(String header, String etag) {
        return Arrays.stream(header.split(",")).map(SearchEntities::bare)
                .anyMatch(tag -> "*".equals(tag) || tag.equals(etag));
    }

    private static String bare(String tag) {
        String bare = tag.trim();
        if (bare.startsWith("W/")) {
            bare = bare.substring(2);
        }
        if (bare.length() >= 2 && bare.startsWith("\"") && bare.endsWith("\"")) {
            bare = bare.substring(1, bare.length() - 1);
        }
        return bare;
    }
}
