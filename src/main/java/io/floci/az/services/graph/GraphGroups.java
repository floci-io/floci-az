package io.floci.az.services.graph;

import io.floci.az.core.AzureRequest;
import io.floci.az.services.entra.DirectoryEntitySet;
import io.floci.az.services.entra.DirectoryObject;
import io.floci.az.services.entra.GraphDirectoryStore;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * {@code POST v1.0/groups} and {@code GET} / {@code PATCH} / {@code DELETE v1.0/groups/{id}}.
 *
 * <p>A created group answers {@code 201} with Graph's default group properties. {@code members@odata.bind}
 * and {@code owners@odata.bind} link the objects they reference, at most 20 between them, as Graph allows on
 * create. No owner is added implicitly: Graph adds the caller only for some delegated callers, which a local
 * token cannot tell apart. A deleted group is gone at once, with its memberships in other groups; this
 * emulator serves no {@code deletedItems} to restore it from.
 */
final class GraphGroups {

    static final int MAX_DISPLAY_NAME = 256;
    static final int MAX_MAIL_NICKNAME = 64;
    static final int MAX_BOUND_RELATIONSHIPS = 20;

    private static final String MEMBERS_BIND = "members@odata.bind";
    private static final String OWNERS_BIND = "owners@odata.bind";

    /** Printable ASCII without the characters Graph refuses in a mail alias: {@code @ () \ [] " ; : <> ,} and space. */
    private static final Pattern MAIL_NICKNAME = Pattern.compile("[!#-'*-+\\--9=?A-Z^-~]+");

    private static final Pattern GUID =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    /** The properties a create may set; the rest are computed or need a later PATCH, and are not stored. */
    private static final Set<String> WRITABLE = Set.of("classification", "description", "displayName", "groupTypes",
            "isAssignableToRole", "mailEnabled", "mailNickname", "membershipRule", "membershipRuleProcessingState",
            "preferredDataLocation", "preferredLanguage", "resourceBehaviorOptions", "resourceProvisioningOptions",
            "securityEnabled", "theme", "visibility");
    private static final Set<String> UPDATABLE = Set.of("description", "displayName", "mailNickname",
            "preferredDataLocation", "securityEnabled", "visibility");

    private final GraphDirectoryStore store;
    private final ObjectMapper mapper;
    private final GraphResponses responses;
    private final String tenantId;
    private final String graphBase;

    GraphGroups(GraphDirectoryStore store, ObjectMapper mapper, GraphResponses responses, String tenantId,
                String graphBase) {
        this.store = store;
        this.mapper = mapper;
        this.responses = responses;
        this.tenantId = tenantId;
        this.graphBase = graphBase;
    }

    Response create(AzureRequest request) {
        Map<String, Object> body = responses.readObject(request);
        if (body == null) {
            return responses.badRequest("The request body is not valid JSON.");
        }
        Optional<String> invalid = invalidRequiredCreateProperty(body);
        if (invalid.isPresent()) {
            return responses.badRequest(invalid.get());
        }
        if (Boolean.TRUE.equals(body.get("mailEnabled")) && !isUnified(body.get("groupTypes"))) {
            return responses.badRequest("The service does not currently support writes of mail-enabled groups. "
                    + "Please ensure that the mail-enablement property is unset or is set to false.");
        }
        List<String> members = new ArrayList<>();
        List<String> owners = new ArrayList<>();
        Optional<Response> unbound = bind(body, members, owners);
        if (unbound.isPresent()) {
            return unbound.get();
        }

        String id = UUID.randomUUID().toString();
        ObjectNode props = mapper.createObjectNode();
        for (Map.Entry<String, Object> entry : body.entrySet()) {
            if (WRITABLE.contains(entry.getKey()) && entry.getValue() != null) {
                props.set(entry.getKey(), mapper.valueToTree(entry.getValue()));
            }
        }
        DirectoryObject created;
        synchronized (store) {
            store.put(new DirectoryObject(id, tenantId, DirectoryEntitySet.GROUPS.setName(), props, null));
            members.forEach(member -> store.addLink(tenantId, id, GraphDirectoryStore.MEMBERS, member));
            owners.forEach(owner -> store.addLink(tenantId, id, GraphDirectoryStore.OWNERS, owner));
            created = store.get(tenantId, DirectoryEntitySet.GROUPS, id).orElseThrow();
        }
        return responses.json(201, group(created));
    }

    Response get(String id) {
        return store.get(tenantId, DirectoryEntitySet.GROUPS, id)
                .map(group -> responses.json(200, group(group)))
                .orElseGet(() -> responses.notFound(id));
    }

    Response patch(String id, AzureRequest request) {
        Map<String, Object> body = responses.readObject(request);
        synchronized (store) {
            Optional<DirectoryObject> current = store.get(tenantId, DirectoryEntitySet.GROUPS, id);
            if (current.isEmpty()) {
                return responses.notFound(id);
            }
            if (body == null) {
                return responses.badRequest("The request body is not valid JSON.");
            }
            Optional<String> invalid = invalidRequiredUpdateProperty(body);
            if (invalid.isPresent()) {
                return responses.badRequest(invalid.get());
            }
            ObjectNode props = current.get().props().deepCopy();
            for (Map.Entry<String, Object> entry : body.entrySet()) {
                if (entry.getValue() == null) {
                    props.remove(entry.getKey());
                } else {
                    props.set(entry.getKey(), mapper.valueToTree(entry.getValue()));
                }
            }
            store.put(new DirectoryObject(current.get().id(), current.get().tenantId(), current.get().entitySet(),
                    props, current.get().created()));
        }
        return responses.noContent();
    }

    Response delete(String id) {
        synchronized (store) {
            if (store.get(tenantId, DirectoryEntitySet.GROUPS, id).isEmpty()) {
                return responses.notFound(id);
            }
            for (String parent : store.linkSources(tenantId, GraphDirectoryStore.MEMBERS, id)) {
                store.removeLink(tenantId, parent, GraphDirectoryStore.MEMBERS, id);
            }
            store.delete(tenantId, DirectoryEntitySet.GROUPS, id); // drops its own members and owners links
        }
        return responses.noContent();
    }

    // ── Validation ───────────────────────────────────────────────────────────────

    private static Optional<String> invalidRequiredUpdateProperty(Map<String, Object> body) {
        for (String property : body.keySet()) {
            if (!UPDATABLE.contains(property)) {
                return Optional.of("Property '" + property + "' cannot be updated.");
            }
        }
        Object visibility = body.get("visibility");
        if (visibility != null && !visibility.equals("Public") && !visibility.equals("Private")) {
            return Optional.of(invalidValue("visibility"));
        }
        Object mailNickname = body.get("mailNickname");
        if (mailNickname != null && mailNickname instanceof String nickname && nickname.contains(".")) {
            return Optional.of(invalidValue("mailNickname"));
        }
        Object preferredDataLocation = body.get("preferredDataLocation");
        if (preferredDataLocation != null && !(preferredDataLocation instanceof String)) {
            return Optional.of(invalidValue("preferredDataLocation"));
        }
        return invalidRequiredProperties(body, false);
    }

    private static Optional<String> invalidRequiredCreateProperty(Map<String, Object> body) {
        return invalidRequiredProperties(body, true);
    }

    private static Optional<String> invalidRequiredProperties(Map<String, Object> body, boolean requireAll) {
        if (requireAll || body.containsKey("displayName")) {
            Optional<String> displayName = requiredString(body, "displayName", MAX_DISPLAY_NAME);
            if (displayName.isPresent()) {
                return displayName;
            }
        }
        if (requireAll || body.containsKey("mailNickname")) {
            Optional<String> mailNickname = requiredString(body, "mailNickname", MAX_MAIL_NICKNAME);
            if (mailNickname.isPresent()) {
                return mailNickname;
            }
            if (!MAIL_NICKNAME.matcher((String) body.get("mailNickname")).matches()) {
                return Optional.of(invalidValue("mailNickname"));
            }
        }
        for (String flag : List.of("mailEnabled", "securityEnabled")) {
            if (requireAll || body.containsKey(flag)) {
                if (body.get(flag) == null) {
                    return Optional.of(requiredValue(flag));
                }
                if (!(body.get(flag) instanceof Boolean)) {
                    return Optional.of(invalidValue(flag));
                }
            }
        }
        Object description = body.get("description");
        if (description != null && !(description instanceof String)) {
            return Optional.of(invalidValue("description"));
        }
        return Optional.empty();
    }

    private static Optional<String> requiredString(Map<String, Object> body, String property, int maxLength) {
        Object value = body.get(property);
        if (value == null) {
            return Optional.of(requiredValue(property));
        }
        if (!(value instanceof String text) || text.isBlank() || text.length() > maxLength) {
            return Optional.of(invalidValue(property));
        }
        return Optional.empty();
    }

    private static String requiredValue(String property) {
        return "A value is required for property '" + property + "' of resource 'Group'.";
    }

    private static String invalidValue(String property) {
        return "Invalid value specified for property '" + property + "' of resource 'Group'.";
    }

    private static boolean isUnified(Object groupTypes) {
        return groupTypes instanceof List<?> types && types.stream().anyMatch("Unified"::equals);
    }

    /**
     * Resolves the {@code @odata.bind} references into {@code members} and {@code owners}: a member is a user,
     * group or service principal of the tenant, an owner a user or service principal, each once.
     */
    private Optional<Response> bind(Map<String, Object> body, List<String> members, List<String> owners) {
        List<String> memberRefs = references(body, MEMBERS_BIND);
        List<String> ownerRefs = references(body, OWNERS_BIND);
        if (memberRefs == null) {
            return Optional.of(responses.badRequest(MEMBERS_BIND + " must be an array of object references."));
        }
        if (ownerRefs == null) {
            return Optional.of(responses.badRequest(OWNERS_BIND + " must be an array of object references."));
        }
        if (memberRefs.size() + ownerRefs.size() > MAX_BOUND_RELATIONSHIPS) {
            return Optional.of(responses.badRequest("A maximum of " + MAX_BOUND_RELATIONSHIPS
                    + " relationships, such as owners and members, can be added as part of group creation."));
        }
        Optional<Response> missing = resolve(memberRefs, members, List.of(DirectoryEntitySet.USERS,
                DirectoryEntitySet.GROUPS, DirectoryEntitySet.SERVICE_PRINCIPALS));
        if (missing.isPresent()) {
            return missing;
        }
        return resolve(ownerRefs, owners, List.of(DirectoryEntitySet.USERS, DirectoryEntitySet.SERVICE_PRINCIPALS));
    }

    /** The bound reference strings; empty when absent, null when not an array of strings. */
    private static List<String> references(Map<String, Object> body, String annotation) {
        Object bound = body.get(annotation);
        if (bound == null) {
            return List.of();
        }
        if (!(bound instanceof List<?> list) || !list.stream().allMatch(String.class::isInstance)) {
            return null;
        }
        return list.stream().map(String.class::cast).toList();
    }

    private Optional<Response> resolve(List<String> references, List<String> into, List<DirectoryEntitySet> sets) {
        Set<String> ids = new LinkedHashSet<>();
        for (String reference : references) {
            String id = lastSegment(reference);
            Optional<DirectoryObject> object = sets.stream()
                    .map(set -> store.get(tenantId, set, id))
                    .flatMap(Optional::stream)
                    .findFirst();
            if (object.isEmpty()) {
                return Optional.of(responses.notFound(id));
            }
            ids.add(object.get().id());
        }
        into.addAll(ids);
        return Optional.empty();
    }

    /** The trailing id of a reference, which points at real Graph ({@code .../users/{id}}, {@code .../directoryObjects/{id}}). */
    private static String lastSegment(String reference) {
        String trimmed = reference.endsWith("/") ? reference.substring(0, reference.length() - 1) : reference;
        return trimmed.substring(trimmed.lastIndexOf('/') + 1);
    }

    // ── Shape ────────────────────────────────────────────────────────────────────

    /** The Graph {@code group} resource with its default properties, as a create answers it. */
    Map<String, Object> group(DirectoryObject group) {
        JsonNode props = group.props();
        String created = group.created() == null ? null : group.created().truncatedTo(ChronoUnit.SECONDS).toString();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("@odata.context", graphBase + "$metadata#groups/$entity");
        body.put("id", group.id());
        body.put("deletedDateTime", null);
        body.put("classification", value(props, "classification"));
        body.put("createdDateTime", created);
        body.put("description", value(props, "description"));
        body.put("displayName", value(props, "displayName"));
        body.put("expirationDateTime", null);
        body.put("groupTypes", list(props, "groupTypes"));
        body.put("isAssignableToRole", value(props, "isAssignableToRole"));
        body.put("mail", null);
        body.put("mailEnabled", value(props, "mailEnabled"));
        body.put("mailNickname", value(props, "mailNickname"));
        body.put("membershipRule", value(props, "membershipRule"));
        body.put("membershipRuleProcessingState", value(props, "membershipRuleProcessingState"));
        body.put("onPremisesDomainName", null);
        body.put("onPremisesLastSyncDateTime", null);
        body.put("onPremisesNetBiosName", null);
        body.put("onPremisesSamAccountName", null);
        body.put("onPremisesSecurityIdentifier", null);
        body.put("onPremisesSyncEnabled", null);
        body.put("preferredDataLocation", value(props, "preferredDataLocation"));
        body.put("preferredLanguage", value(props, "preferredLanguage"));
        body.put("proxyAddresses", List.of());
        body.put("renewedDateTime", created);
        body.put("resourceBehaviorOptions", list(props, "resourceBehaviorOptions"));
        body.put("resourceProvisioningOptions", list(props, "resourceProvisioningOptions"));
        body.put("securityEnabled", value(props, "securityEnabled"));
        body.put("securityIdentifier", securityIdentifier(group.id()));
        body.put("theme", value(props, "theme"));
        body.put("visibility", value(props, "visibility"));
        body.put("onPremisesProvisioningErrors", List.of());
        return body;
    }

    private Object value(JsonNode props, String property) {
        JsonNode node = props.get(property);
        return node == null || node.isNull() ? null : mapper.convertValue(node, Object.class);
    }

    private Object list(JsonNode props, String property) {
        Object value = value(props, property);
        return value == null ? List.of() : value;
    }

    /**
     * The {@code S-1-12-1-...} SID Entra derives from an object id: the GUID's 16 bytes, in their Windows
     * order, read as four little-endian unsigned 32-bit integers. Null for an id that is not a GUID, which a
     * directory seed may use.
     */
    static String securityIdentifier(String objectId) {
        if (objectId == null || !GUID.matcher(objectId).matches()) {
            return null;
        }
        String hex = objectId.replace("-", "");
        return "S-1-12-1-" + Long.parseLong(hex.substring(0, 8), 16)
                + "-" + Long.parseLong(hex.substring(12, 16) + hex.substring(8, 12), 16)
                + "-" + Long.parseLong(reverseBytes(hex.substring(16, 24)), 16)
                + "-" + Long.parseLong(reverseBytes(hex.substring(24, 32)), 16);
    }

    private static String reverseBytes(String hex) {
        StringBuilder reversed = new StringBuilder(hex.length());
        for (int i = hex.length() - 2; i >= 0; i -= 2) {
            reversed.append(hex, i, i + 2);
        }
        return reversed.toString();
    }
}
