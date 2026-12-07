package io.floci.az.services.monitor;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.arm.ArmErrors;
import io.floci.az.core.arm.ArmJson;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.ArmResourceStore;
import io.floci.az.core.arm.ArmResources;
import io.floci.az.core.arm.ArmScope;
import io.floci.core.storage.StorageFactory;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code Microsoft.Insights/metricAlerts} (2018-03-01): metric alert rules as ARM documents. A rule is stored and
 * answered as sent, with no metric evaluated and no action fired. Its location is always {@code global}.
 */
class MonitorMetricAlerts {

    static final String TYPE = "Microsoft.Insights/metricAlerts";

    /** A metric alert rule ({@code MetricAlerts_*}). Its {@code /status} children are not served and answer 404. */
    private static final Pattern RULE_PATTERN = Pattern.compile(
        "(subscriptions/[^/]+/resourceGroups/[^/]+/providers/Microsoft\\.Insights/metricAlerts/[^/?]+)/?(?:\\?.*)?",
        Pattern.CASE_INSENSITIVE);

    /** The members {@code MetricAlertProperties} requires. */
    private static final List<String> REQUIRED = List.of("severity", "enabled", "scopes", "evaluationFrequency",
        "windowSize", "criteria");
    private static final String LOCATION = "global";
    private static final int MAX_SEVERITY = 4;

    private final ArmResourceStore<Map<String, Object>> rules;

    MonitorMetricAlerts(StorageFactory factory) {
        this.rules = ArmResourceStore.create(factory, "monitor", TYPE, documentType(),
            document -> String.valueOf(document.get("id")), key -> false);
    }

    Response handle(AzureRequest req, String path, String method) {
        Matcher m = RULE_PATTERN.matcher(path);
        if (!m.matches()) {
            return ArmErrors.notFound("Resource not found: " + path);
        }
        ArmResourceId id = ArmResourceId.parse("/" + m.group(1)).orElseThrow();
        return switch (method) {
            case "PUT" -> put(req, id);
            case "GET" -> rules.get(id)
                .map(rule -> ok(rule.value()))
                .orElseGet(() -> notFound(id));
            case "PATCH" -> patch(req, id);
            case "DELETE" -> rules.delete(id).isPresent() ? Response.ok().build() : Response.noContent().build();
            default -> Response.status(405).build();
        };
    }

    /** {@code MetricAlerts_CreateOrUpdate}: the rule as sent, with the read-only members Azure fills in. */
    private Response put(AzureRequest req, ArmResourceId id) {
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        Map<String, Object> properties = properties(body);
        Response invalid = validate(properties);
        if (invalid != null) {
            return invalid;
        }
        Map<String, Object> rule = rules.createOrUpdate(id, existing -> document(
            existing.map(stored -> String.valueOf(stored.get("id"))).orElse(id.id()),
            existing.map(stored -> String.valueOf(stored.get("name"))).orElse(id.name()),
            tags(body), properties)).stored().value();
        return ok(rule);
    }

    /**
     * {@code MetricAlerts_Update}: the members a {@code MetricAlertResourcePatch} sends replace the stored ones, and
     * {@code tags}, when sent, replaces the tags.
     */
    private synchronized Response patch(AzureRequest req, ArmResourceId id) {
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        Map<String, Object> sent = properties(body);
        Map<String, Object> sentTags = tags(body);
        if (rules.get(id).isEmpty()) {
            return notFound(id);
        }
        Map<String, Object> merged = new LinkedHashMap<>(ArmJson.cast(rules.get(id).orElseThrow().value()
            .get("properties")));
        merged.putAll(sent);
        Response invalid = validate(merged);
        if (invalid != null) {
            return invalid;
        }
        return rules.update(id, existing -> document(String.valueOf(existing.get("id")),
                String.valueOf(existing.get("name")),
                sentTags != null ? sentTags : existingTags(existing), merged))
            .map(rule -> ok(rule.value()))
            .orElseGet(() -> notFound(id));
    }

    /** A {@code 400 BadRequest} naming the first required member missing or invalid, or null when there is none. */
    private static Response validate(Map<String, Object> properties) {
        for (String member : REQUIRED) {
            if (properties.get(member) == null) {
                return badRequest("The property '" + member + "' is required.");
            }
        }
        if (!(properties.get("severity") instanceof Number severity)
            || severity.intValue() < 0 || severity.intValue() > MAX_SEVERITY) {
            return badRequest("The property 'severity' must be an integer from 0 to " + MAX_SEVERITY + ".");
        }
        if (!(properties.get("scopes") instanceof List<?> scopes) || scopes.isEmpty()) {
            return badRequest("The property 'scopes' must name at least one resource.");
        }
        if (!(properties.get("criteria") instanceof Map<?, ?> criteria) || criteria.get("odata.type") == null) {
            return badRequest("The property 'criteria' must carry an 'odata.type'.");
        }
        return null;
    }

    /**
     * The stored rule. {@code autoMitigate} defaults to true, as the API describes it; {@code lastUpdatedTime} is
     * the time of this write and {@code isMigrated} is false, both read-only, so a client's values are ignored.
     */
    private static Map<String, Object> document(String id, String name, Map<String, Object> tags,
                                                Map<String, Object> sent) {
        Map<String, Object> properties = new LinkedHashMap<>(sent);
        properties.putIfAbsent("autoMitigate", true);
        properties.put("lastUpdatedTime", Instant.now().toString());
        properties.put("isMigrated", false);

        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("id", id);
        rule.put("name", name);
        rule.put("type", TYPE);
        rule.put("location", LOCATION);
        if (tags != null) {
            rule.put("tags", tags);
        }
        rule.put("properties", properties);
        return rule;
    }

    List<Map<String, Object>> list(ArmScope scope) {
        return rules.list(scope).stream().map(ArmResourceStore.Stored::value).toList();
    }

    List<Map<String, Object>> indexEntries(ArmScope scope) {
        return list(scope).stream().map(ArmResources::indexEntry).toList();
    }

    void clear() {
        rules.clear();
    }

    private static Map<String, Object> properties(Map<String, Object> body) {
        return body.get("properties") instanceof Map<?, ?> ? new LinkedHashMap<>(ArmJson.cast(body.get("properties")))
            : new LinkedHashMap<>();
    }

    /** The tags a request carries, or null when it carries none. */
    private static Map<String, Object> tags(Map<String, Object> body) {
        return body.get("tags") instanceof Map<?, ?> ? new LinkedHashMap<>(ArmJson.cast(body.get("tags"))) : null;
    }

    private static Map<String, Object> existingTags(Map<String, Object> rule) {
        return rule.get("tags") instanceof Map<?, ?> ? ArmJson.cast(rule.get("tags")) : null;
    }

    private static Response ok(Map<String, Object> rule) {
        return Response.ok(rule).type(MediaType.APPLICATION_JSON).build();
    }

    private static Response notFound(ArmResourceId id) {
        return ArmErrors.notFound("The Resource '" + TYPE + "/" + id.name() + "' under resource group '"
            + id.resourceGroup() + "' was not found. For more details please go to https://aka.ms/ARMResourceNotFoundFix");
    }

    private static Response badRequest(String message) {
        return ArmErrors.error(400, "BadRequest", message);
    }

    @SuppressWarnings("unchecked")
    private static Class<Map<String, Object>> documentType() {
        return (Class<Map<String, Object>>) (Class<?>) Map.class;
    }
}
