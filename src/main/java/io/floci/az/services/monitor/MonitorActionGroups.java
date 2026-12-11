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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code Microsoft.Insights/actionGroups} (2023-01-01): action groups as ARM documents. A group is stored and
 * answered as sent; no receiver is ever notified. Its location is kept as sent: {@code global}, or the region of a
 * regional action group.
 */
class MonitorActionGroups {

    static final String TYPE = "Microsoft.Insights/actionGroups";

    /**
     * The {@code type} a group answers, as the 2023-01-01 spec examples spell it. {@link #TYPE} stays the registered
     * type the store keys on; ARM compares types case-insensitively, so the two name the same resource type.
     */
    static final String WIRE_TYPE = "Microsoft.Insights/ActionGroups";

    /**
     * An action group ({@code ActionGroups_*}). Its {@code createNotifications}, {@code notificationStatus} and
     * {@code subscribe} children are not served and answer 404.
     */
    private static final Pattern GROUP_PATTERN = Pattern.compile(
        "(subscriptions/[^/]+/resourceGroups/[^/]+/providers/Microsoft\\.Insights/actionGroups/[^/?]+)/?(?:\\?.*)?",
        Pattern.CASE_INSENSITIVE);

    /**
     * Each receiver list of an {@code ActionGroup} and the members its receiver definition requires. Every response
     * carries all of them, empty when none was sent, as Azure answers them.
     */
    private static final Map<String, List<String>> RECEIVERS = receivers();
    /** The receivers whose read-only {@code status} Azure fills in. */
    private static final List<String> RECEIVERS_WITH_STATUS = List.of("emailReceivers", "smsReceivers");
    /** The boolean members of the receiver definitions; every other member they declare is a string. */
    private static final Set<String> BOOLEAN_MEMBERS = Set.of("useCommonAlertSchema", "useAadAuth", "isGlobalRunbook");
    /** The string members of the receiver definitions. */
    private static final Set<String> STRING_MEMBERS = Set.of("name", "emailAddress", "countryCode", "phoneNumber",
        "serviceUri", "objectId", "identifierUri", "tenantId", "workspaceId", "connectionId", "ticketConfiguration",
        "region", "eventHubNameSpace", "eventHubName", "subscriptionId", "automationAccountId", "runbookName",
        "webhookResourceId", "resourceId", "callbackUrl", "functionAppResourceId", "functionName", "httpTriggerUrl",
        "roleId");
    /** The members of a request body that must be JSON objects when they are sent. */
    private static final List<String> OBJECT_MEMBERS = List.of("properties", "tags");
    private static final int MAX_SHORT_NAME = 12;
    private static final String ENABLED_STATUS = "Enabled";

    private final ArmResourceStore<Map<String, Object>> groups;

    MonitorActionGroups(StorageFactory factory) {
        this.groups = ArmResourceStore.create(factory, "monitor", TYPE, documentType(),
            document -> String.valueOf(document.get("id")), key -> false);
    }

    Response handle(AzureRequest req, String path, String method) {
        Matcher m = GROUP_PATTERN.matcher(path);
        if (!m.matches()) {
            return ArmErrors.notFound("Resource not found: " + path);
        }
        ArmResourceId id = ArmResourceId.parse("/" + m.group(1)).orElseThrow();
        return switch (method) {
            case "PUT" -> put(req, id);
            case "GET" -> groups.get(id)
                .map(group -> ok(200, group.value()))
                .orElseGet(() -> notFound(id));
            case "PATCH" -> patch(req, id);
            case "DELETE" -> delete(id);
            default -> Response.status(405).build();
        };
    }

    /**
     * {@code ActionGroups_CreateOrUpdate}: the group as sent, with the read-only members Azure fills in; 201 when it
     * is created and 200 when it replaces one. Every write holds this object's lock, so a PATCH's read, change and
     * write is one step against PUT and DELETE.
     */
    private synchronized Response put(AzureRequest req, ArmResourceId id) {
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        Response malformed = malformed(body);
        if (malformed != null) {
            return malformed;
        }
        if (!(body.get("location") instanceof String location) || location.isBlank()) {
            return ArmErrors.error(400, "LocationRequired", "The location property is required for this definition.");
        }
        Map<String, Object> properties = properties(body);
        Response invalid = validate(properties);
        if (invalid != null) {
            return invalid;
        }
        ArmResourceStore.Written<Map<String, Object>> written = groups.createOrUpdate(id, existing -> document(
            existing.map(stored -> String.valueOf(stored.get("id"))).orElse(id.id()),
            existing.map(stored -> String.valueOf(stored.get("name"))).orElse(id.name()),
            location, tags(body), properties));
        return ok(written.created() ? 201 : 200, written.stored().value());
    }

    /**
     * {@code ActionGroups_Update}: an {@code ActionGroupPatchBody} changes only {@code properties.enabled} and, when
     * it sends them, the tags.
     */
    private synchronized Response patch(AzureRequest req, ArmResourceId id) {
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        Response malformed = malformed(body);
        if (malformed != null) {
            return malformed;
        }
        Map<String, Object> sent = properties(body);
        Object enabled = sent.get("enabled");
        if (sent.containsKey("enabled") && !(enabled instanceof Boolean)) {
            return badRequest("The property 'enabled' must be true or false.");
        }
        Optional<ArmResourceStore.Stored<Map<String, Object>>> current = groups.get(id);
        if (current.isEmpty()) {
            return notFound(id);
        }
        Map<String, Object> existing = current.get().value();
        Map<String, Object> properties = new LinkedHashMap<>(ArmJson.cast(existing.get("properties")));
        if (enabled != null) {
            properties.put("enabled", enabled);
        }
        Map<String, Object> sentTags = tags(body);
        Map<String, Object> group = new LinkedHashMap<>(existing);
        if (sentTags != null) {
            group.put("tags", sentTags);
        }
        group.put("properties", properties);
        return ok(200, groups.put(group).value());
    }

    /** {@code ActionGroups_Delete}: 200 when a group was deleted, 204 when there was none. */
    private synchronized Response delete(ArmResourceId id) {
        return groups.delete(id).isPresent() ? Response.ok().build() : Response.noContent().build();
    }

    /**
     * A {@code 400 BadRequest} when {@code properties} or {@code tags} is sent but is not an object, else null. An
     * explicit JSON null is sent, and is not an object.
     */
    private static Response malformed(Map<String, Object> body) {
        for (String member : OBJECT_MEMBERS) {
            if (body.containsKey(member) && !(body.get(member) instanceof Map<?, ?>)) {
                return badRequest("The property '" + member + "' must be an object.");
            }
        }
        return null;
    }

    /** A {@code 400 BadRequest} naming the first member missing or invalid, or null when there is none. */
    private static Response validate(Map<String, Object> properties) {
        if (!(properties.get("groupShortName") instanceof String shortName) || shortName.isBlank()) {
            return badRequest("The property 'groupShortName' is required.");
        }
        if (shortName.length() > MAX_SHORT_NAME) {
            return badRequest("The property 'groupShortName' must be at most " + MAX_SHORT_NAME + " characters.");
        }
        if (!(properties.get("enabled") instanceof Boolean)) {
            return badRequest("The property 'enabled' is required and must be true or false.");
        }
        for (Map.Entry<String, List<String>> receiver : RECEIVERS.entrySet()) {
            if (!properties.containsKey(receiver.getKey())) {
                continue;
            }
            Response invalid = validateReceivers(receiver.getKey(), receiver.getValue(), properties.get(receiver.getKey()));
            if (invalid != null) {
                return invalid;
            }
        }
        return null;
    }

    /**
     * A sent receiver list is an array of objects that each carry the members its definition requires, with every
     * member it sends of its declared type.
     */
    private static Response validateReceivers(String list, List<String> required, Object sent) {
        if (!(sent instanceof List<?> receivers)) {
            return badRequest("The property '" + list + "' must be an array.");
        }
        for (int i = 0; i < receivers.size(); i++) {
            if (!(receivers.get(i) instanceof Map<?, ?> receiver)) {
                return badRequest("The property '" + list + "[" + i + "]' must be an object.");
            }
            for (String member : required) {
                if (receiver.get(member) == null) {
                    return badRequest("The property '" + list + "[" + i + "]." + member + "' is required.");
                }
            }
            for (Map.Entry<?, ?> member : receiver.entrySet()) {
                String type = memberType(String.valueOf(member.getKey()), member.getValue());
                if (type != null) {
                    return badRequest("The property '" + list + "[" + i + "]." + member.getKey() + "' must be "
                        + type + ".");
                }
            }
        }
        return null;
    }

    /** The type a declared receiver member must have when its value does not have it, else null. */
    private static String memberType(String member, Object value) {
        if (BOOLEAN_MEMBERS.contains(member) && !(value instanceof Boolean)) {
            return "true or false";
        }
        if (STRING_MEMBERS.contains(member) && !(value instanceof String)) {
            return "a string";
        }
        return null;
    }

    /**
     * The stored group: every receiver list, empty when none was sent, and email and SMS receivers with the
     * read-only {@code status} {@code Enabled}, whatever a client sends for it. The other receivers define no
     * {@code status}, and one a client sends is dropped.
     */
    private static Map<String, Object> document(String id, String name, String location, Map<String, Object> tags,
                                                Map<String, Object> sent) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("groupShortName", sent.get("groupShortName"));
        properties.put("enabled", sent.get("enabled"));
        for (String list : RECEIVERS.keySet()) {
            properties.put(list, receivers(list, sent.get(list)));
        }
        Map<String, Object> group = new LinkedHashMap<>();
        group.put("id", id);
        group.put("name", name);
        group.put("type", WIRE_TYPE);
        group.put("location", location);
        if (tags != null) {
            group.put("tags", tags);
        }
        group.put("properties", properties);
        return group;
    }

    private static List<Map<String, Object>> receivers(String list, Object sent) {
        List<Map<String, Object>> receivers = new ArrayList<>();
        if (sent instanceof List<?> items) {
            for (Object item : items) {
                Map<String, Object> receiver = new LinkedHashMap<>(ArmJson.cast(item));
                if (RECEIVERS_WITH_STATUS.contains(list)) {
                    receiver.put("status", ENABLED_STATUS);
                } else {
                    receiver.remove("status");
                }
                receivers.add(receiver);
            }
        }
        return receivers;
    }

    List<Map<String, Object>> list(ArmScope scope) {
        return groups.list(scope).stream().map(ArmResourceStore.Stored::value).toList();
    }

    List<Map<String, Object>> indexEntries(ArmScope scope) {
        return list(scope).stream().map(ArmResources::indexEntry).toList();
    }

    synchronized void clear() {
        groups.clear();
    }

    private static Map<String, Object> properties(Map<String, Object> body) {
        return body.get("properties") instanceof Map<?, ?> ? new LinkedHashMap<>(ArmJson.cast(body.get("properties")))
            : new LinkedHashMap<>();
    }

    /** The tags a request carries, or null when it carries none. */
    private static Map<String, Object> tags(Map<String, Object> body) {
        return body.get("tags") instanceof Map<?, ?> ? new LinkedHashMap<>(ArmJson.cast(body.get("tags"))) : null;
    }

    private static Map<String, List<String>> receivers() {
        Map<String, List<String>> receivers = new LinkedHashMap<>();
        receivers.put("emailReceivers", List.of("name", "emailAddress"));
        receivers.put("smsReceivers", List.of("name", "countryCode", "phoneNumber"));
        receivers.put("webhookReceivers", List.of("name", "serviceUri"));
        receivers.put("itsmReceivers", List.of("name", "workspaceId", "connectionId", "ticketConfiguration", "region"));
        receivers.put("azureAppPushReceivers", List.of("name", "emailAddress"));
        receivers.put("automationRunbookReceivers",
            List.of("automationAccountId", "runbookName", "webhookResourceId", "isGlobalRunbook"));
        receivers.put("voiceReceivers", List.of("name", "countryCode", "phoneNumber"));
        receivers.put("logicAppReceivers", List.of("name", "resourceId", "callbackUrl"));
        receivers.put("azureFunctionReceivers",
            List.of("name", "functionAppResourceId", "functionName", "httpTriggerUrl"));
        receivers.put("armRoleReceivers", List.of("name", "roleId"));
        receivers.put("eventHubReceivers", List.of("name", "eventHubNameSpace", "eventHubName", "subscriptionId"));
        return receivers;
    }

    private static Response ok(int status, Map<String, Object> group) {
        return Response.status(status).entity(group).type(MediaType.APPLICATION_JSON).build();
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
