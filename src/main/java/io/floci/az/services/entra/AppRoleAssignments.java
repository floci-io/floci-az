package io.floci.az.services.entra;

import io.floci.az.services.entra.DirectoryReader.DirectoryServicePrincipal;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * App role assignments: who holds which of a resource application's {@code appRoles}. They are kept
 * on the resource's service principal, which is where Graph serves them
 * ({@code /servicePrincipals/{id}/appRoleAssignedTo}), and they become the {@code roles} claim of
 * a token issued for that resource.
 */
@ApplicationScoped
public class AppRoleAssignments {

    /** Where the assignments live on the resource service principal's stored properties. */
    static final String ASSIGNED_TO = "appRoleAssignedTo";

    /** Graph's id for "default access": an assignment with no role, which adds nothing to {@code roles}. */
    private static final String DEFAULT_ACCESS = "00000000-0000-0000-0000-000000000000";

    private final GraphDirectoryStore store;
    private final DirectoryReader directory;

    @Inject
    public AppRoleAssignments(GraphDirectoryStore store, DirectoryReader directory) {
        this.store = store;
        this.directory = directory;
    }

    /** Why an assignment was refused, with the Graph error it maps to. */
    public enum Refusal {
        RESOURCE_NOT_FOUND, PRINCIPAL_NOT_FOUND, RESOURCE_MISMATCH, ROLE_NOT_FOUND, MISSING_FIELD, ALREADY_ASSIGNED
    }

    /** The outcome of {@link #assign}: the stored assignment, or why it was refused. */
    public record Outcome(ObjectNode assignment, Refusal refusal, String detail) {
    }

    /**
     * The assignments held on {@code resourceId}, or empty when there is no such service principal. One whose
     * principal was deleted since is left out, as Graph removes it with the principal.
     */
    public Optional<List<ObjectNode>> list(String tenantId, String resourceId) {
        return store.get(tenantId, DirectoryEntitySet.SERVICE_PRINCIPALS, resourceId).map(sp -> {
            List<ObjectNode> out = new ArrayList<>();
            for (JsonNode node : sp.props().path(ASSIGNED_TO)) {
                if (node instanceof ObjectNode assignment
                        && principal(tenantId, assignment.path("principalId").asString("")).isPresent()) {
                    out.add(assignment.deepCopy());
                }
            }
            return out;
        });
    }

    /**
     * Grants {@code appRoleId} of the resource to {@code principalId} (a user, a group or a service
     * principal), as Graph's {@code POST /servicePrincipals/{id}/appRoleAssignedTo} does.
     */
    public Outcome assign(String tenantId, String resourceId, String principalId, String bodyResourceId,
                          String appRoleId) {
        // Every directory write holds the store's lock, so one that overlaps this read and write is not lost.
        synchronized (store) {
            return assignLocked(tenantId, resourceId, principalId, bodyResourceId, appRoleId);
        }
    }

    private Outcome assignLocked(String tenantId, String resourceId, String principalId, String bodyResourceId,
                                 String appRoleId) {
        Optional<DirectoryObject> resource = store.get(tenantId, DirectoryEntitySet.SERVICE_PRINCIPALS, resourceId);
        if (resource.isEmpty()) {
            return refused(Refusal.RESOURCE_NOT_FOUND, resourceId);
        }
        String missing = isBlank(principalId) ? "principalId" : isBlank(bodyResourceId) ? "resourceId"
                : isBlank(appRoleId) ? "appRoleId" : null;
        if (missing != null) {
            return refused(Refusal.MISSING_FIELD, missing);
        }
        if (!bodyResourceId.equalsIgnoreCase(resourceId)) {
            return refused(Refusal.RESOURCE_MISMATCH, bodyResourceId);
        }
        String resourceAppId = resource.get().text("appId");
        if (!DEFAULT_ACCESS.equals(appRoleId) && roleValue(tenantId, resourceAppId, appRoleId).isEmpty()) {
            return refused(Refusal.ROLE_NOT_FOUND, resourceAppId);
        }
        Optional<Principal> principal = principal(tenantId, principalId);
        if (principal.isEmpty()) {
            return refused(Refusal.PRINCIPAL_NOT_FOUND, principalId);
        }

        for (JsonNode held : resource.get().props().path(ASSIGNED_TO)) {
            if (principal.get().id().equalsIgnoreCase(held.path("principalId").asString(""))
                    && appRoleId.equalsIgnoreCase(held.path("appRoleId").asString(""))) {
                return refused(Refusal.ALREADY_ASSIGNED, principalId);
            }
        }

        ObjectNode assignment = JsonNodeFactory.instance.objectNode();
        assignment.put("id", UUID.randomUUID().toString());
        assignment.put("deletedDateTime", (String) null);
        assignment.put("appRoleId", appRoleId);
        assignment.put("createdDateTime", Instant.now().toString());
        assignment.put("principalDisplayName", principal.get().displayName());
        assignment.put("principalId", principal.get().id());
        assignment.put("principalType", principal.get().type());
        assignment.put("resourceDisplayName", resource.get().text("displayName"));
        assignment.put("resourceId", resource.get().id());

        ObjectNode props = resource.get().props().deepCopy();
        ArrayNode assigned = props.has(ASSIGNED_TO) && props.get(ASSIGNED_TO).isArray()
                ? (ArrayNode) props.get(ASSIGNED_TO) : props.putArray(ASSIGNED_TO);
        assigned.add(assignment);
        store.put(new DirectoryObject(resource.get().id(), tenantId, resource.get().entitySet(), props,
                resource.get().created()));
        return new Outcome(assignment.deepCopy(), null, null);
    }

    /** Removes one assignment; false when the service principal or the assignment does not exist. */
    public boolean remove(String tenantId, String resourceId, String assignmentId) {
        synchronized (store) {
            return removeLocked(tenantId, resourceId, assignmentId);
        }
    }

    private boolean removeLocked(String tenantId, String resourceId, String assignmentId) {
        Optional<DirectoryObject> resource = store.get(tenantId, DirectoryEntitySet.SERVICE_PRINCIPALS, resourceId);
        if (resource.isEmpty()) {
            return false;
        }
        ObjectNode props = resource.get().props().deepCopy();
        JsonNode assigned = props.path(ASSIGNED_TO);
        ArrayNode kept = JsonNodeFactory.instance.arrayNode();
        boolean removed = false;
        for (JsonNode node : assigned) {
            if (assignmentId.equalsIgnoreCase(node.path("id").asString(""))) {
                removed = true;
            } else {
                kept.add(node);
            }
        }
        if (removed) {
            props.set(ASSIGNED_TO, kept);
            store.put(new DirectoryObject(resource.get().id(), tenantId, resource.get().entitySet(), props,
                    resource.get().created()));
        }
        return removed;
    }

    /**
     * The {@code roles} claim of a token for {@code audience}: the values of the enabled app roles assigned to
     * any of {@code principalIds}, in the order the application defines them. Empty when {@code audience} names
     * no registered application, as Graph's does not.
     */
    List<String> roles(String tenantId, String audience, Collection<String> principalIds) {
        if (audience == null) {
            return List.of();
        }
        String resourceAppId = directory.resourceApplication(tenantId, audience)
                .map(DirectoryReader.ResourceApplication::appId).orElse(null);
        if (resourceAppId == null) {
            return List.of();
        }
        Optional<DirectoryServicePrincipal> resource = directory.servicePrincipalByAppId(tenantId, resourceAppId);
        if (resource.isEmpty()) {
            return List.of();
        }
        Set<String> heldRoleIds = new LinkedHashSet<>();
        for (ObjectNode assignment : list(tenantId, resource.get().id()).orElse(List.of())) {
            String principal = assignment.path("principalId").asString("");
            if (principalIds.stream().anyMatch(principal::equalsIgnoreCase)) {
                heldRoleIds.add(assignment.path("appRoleId").asString("").toLowerCase(Locale.ROOT));
            }
        }
        List<String> values = new ArrayList<>();
        for (JsonNode role : appRoles(tenantId, resourceAppId)) {
            String id = role.path("id").asString("").toLowerCase(Locale.ROOT);
            String value = role.path("value").asString(null);
            if (heldRoleIds.contains(id) && value != null && !value.isBlank()
                    && role.path("isEnabled").asBoolean(true) && !values.contains(value)) {
                values.add(value);
            }
        }
        return values;
    }

    /**
     * The {@code roles} claim of a user's token for {@code audience}: roles assigned to the user directly or to
     * a group the user belongs to (direct membership; nested groups are not modelled).
     */
    List<String> userRoles(String tenantId, String audience, String userId) {
        Set<String> principals = new LinkedHashSet<>();
        principals.add(userId);
        principals.addAll(directory.memberGroupIds(tenantId, userId));
        return roles(tenantId, audience, principals);
    }

    private Optional<String> roleValue(String tenantId, String resourceAppId, String appRoleId) {
        for (JsonNode role : appRoles(tenantId, resourceAppId)) {
            if (appRoleId.equalsIgnoreCase(role.path("id").asString(""))) {
                return Optional.of(role.path("value").asString(""));
            }
        }
        return Optional.empty();
    }

    private JsonNode appRoles(String tenantId, String appId) {
        return store.findByAlternateKey(tenantId, DirectoryEntitySet.APPLICATIONS, "appId", appId)
                .map(app -> app.props().path("appRoles"))
                .orElse(JsonNodeFactory.instance.arrayNode());
    }

    private record Principal(String id, String type, String displayName) {
    }

    private Optional<Principal> principal(String tenantId, String id) {
        Optional<Principal> user = directory.user(tenantId, id)
                .map(u -> new Principal(u.id(), "User", u.displayName()));
        if (user.isPresent()) {
            return user;
        }
        Optional<Principal> group = directory.group(tenantId, id)
                .map(g -> new Principal(g.id(), "Group", g.displayName()));
        if (group.isPresent()) {
            return group;
        }
        return directory.servicePrincipal(tenantId, id)
                .map(sp -> new Principal(sp.id(), "ServicePrincipal", sp.displayName()));
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static Outcome refused(Refusal refusal, String detail) {
        return new Outcome(null, refusal, detail);
    }
}
