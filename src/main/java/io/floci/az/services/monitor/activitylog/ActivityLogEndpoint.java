package io.floci.az.services.monitor.activitylog;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.directory.AzureDirectory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * {@code GET /subscriptions/{sub}/providers/Microsoft.Insights/eventtypes/management/values}: the Activity
 * Logs list operation, and its tenant ({@code /providers/Microsoft.Insights/eventtypes/management/values}) and
 * management-group ({@code /providers/Microsoft.Management/managementGroups/{id}/providers/...}) forms, which
 * list the entries generated outside any subscription, with its {@code $filter} grammar (optional on the tenant
 * list), {@code $select} projection and {@code nextLink}
 * paging through an opaque {@code $skiptoken} that names the entry the previous page ended on, so a
 * page stays stable while writes keep adding entries. Errors use this API's own flat {@code ErrorResponse}
 * ({@code {"code": ..., "message": ...}}), not ARM's {@code error} wrapper.
 */
@ApplicationScoped
public class ActivityLogEndpoint {

    static final String PATH_MARKER = "/providers/microsoft.insights/eventtypes/management/values";

    private final ActivityLog log;
    private final AzureDirectory directory;
    private final int pageSize;

    @Inject
    public ActivityLogEndpoint(ActivityLog log, AzureDirectory directory, EmulatorConfig config) {
        this.log = log;
        this.directory = directory;
        this.pageSize = Math.max(1, config.services().monitor().activityLog().pageSize());
    }

    static Response error(int status, String code, String message) {
        return Response.status(status)
                .entity(Map.of("code", code, "message", message))
                .type(MediaType.APPLICATION_JSON)
                .build();
    }

    public static boolean matches(String path) {
        int query = path.indexOf('?');
        String resource = (query >= 0 ? path.substring(0, query) : path).toLowerCase(Locale.ROOT);
        return resource.endsWith(PATH_MARKER.substring(1)) || resource.endsWith(PATH_MARKER);
    }

    public Response list(AzureRequest req, ActivityLogScope scope) {
        if (!"GET".equalsIgnoreCase(req.method())) {
            return error(405, "MethodNotAllowed",
                "The requested resource does not support http method '" + req.method() + "'.");
        }
        String rawFilter = req.queryParams().get("$filter");
        Predicate<ActivityLogEvent> filter;
        try {
            // TenantActivityLogs_List declares $filter optional and answers without one; the other lists require it.
            filter = scope.isTenant() && (rawFilter == null || rawFilter.isBlank())
                ? event -> true : ActivityLogFilter.parse(rawFilter);
        } catch (ActivityLogFilter.InvalidFilterException e) {
            return error(400, "BadRequest", e.getMessage());
        }
        Set<String> select = select(req.queryParams().get("$select"));

        long before = Long.MAX_VALUE;
        String token = req.queryParams().get("$skiptoken");
        if (token != null && !token.isBlank()) {
            Long cursor = decode(token);
            if (cursor == null) {
                return error(400, "BadRequest", "The provided $skiptoken is invalid.");
            }
            before = cursor;
        }
        // A tenant or management-group log holds the caller's tenant's entries only.
        ActivityLogScope read = scope.subscriptionId() == null
            ? scope.ofTenant(ActivityLogScope.callerTenantId(directory, req.scope())) : scope;
        List<ActivityLog.Entry> entries = log.query(read.holds().and(filter), before);
        int to = Math.min(pageSize, entries.size());
        List<Map<String, Object>> value = new ArrayList<>();
        for (ActivityLog.Entry entry : entries.subList(0, to)) {
            value.add(entry.event().toJson(select));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("value", value);
        if (to < entries.size()) {
            body.put("nextLink", nextLink(req, scope, entries.get(to - 1).sequence()));
        }
        return Response.ok(body).build();
    }

    private static Set<String> select(String raw) {
        Set<String> out = new LinkedHashSet<>();
        if (raw != null) {
            for (String name : raw.split(",")) {
                if (!name.isBlank()) {
                    out.add(name.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        return out;
    }

    private static String nextLink(AzureRequest req, ActivityLogScope scope, long lastSequence) {
        String base = (req.secure() ? "https://" : "http://") + (req.authority() == null ? req.host() : req.authority());
        StringBuilder link = new StringBuilder(base == null || base.endsWith("//") ? "" : base);
        link.append(scope.path());
        link.append("?api-version=").append(req.queryParams().getOrDefault("api-version", "2015-04-01"));
        for (String param : List.of("$filter", "$select")) {
            String value = req.queryParams().get(param);
            if (value != null) {
                link.append('&').append(param).append('=').append(URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20"));
            }
        }
        link.append("&$skiptoken=").append(encode(lastSequence));
        return link.toString();
    }

    /** A cursor naming the last entry served: the next page holds the entries recorded before it. */
    static String encode(long lastSequence) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(("before:" + lastSequence).getBytes(StandardCharsets.UTF_8));
    }

    /** The sequence number a cursor names, or null when the token is malformed or not positive. */
    static Long decode(String token) {
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
            if (!decoded.startsWith("before:")) {
                return null;
            }
            long sequence = Long.parseLong(decoded.substring(7));
            return sequence > 0 ? sequence : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
