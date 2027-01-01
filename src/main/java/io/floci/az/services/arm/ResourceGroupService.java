package io.floci.az.services.arm;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.ArmRouter;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.RequestUrls;
import io.floci.az.core.arm.ArmErrors;
import io.floci.az.core.arm.ArmJson;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.ResourceGroupCleanup;
import io.floci.az.core.cloud.CloudDefaults;
import io.floci.az.core.directory.ResourceGroup;
import io.floci.az.core.directory.ResourceGroups;
import io.floci.core.json.CoreJackson;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * {@code Microsoft.Resources/resourceGroups}: the group's own operations, and the cascade a delete runs.
 *
 * <p>Wire contract, Resources spec 2024-11-01 (the version the az CLI pins; azurerm pins 2023-07-01, whose
 * operations and codes are the same): {@code ResourceGroups_CreateOrUpdate} answers 200 or 201,
 * {@code ResourceGroups_CheckExistence} 204 or 404, {@code ResourceGroups_Update} (PATCH) 200 and keeps every
 * field the body leaves out, and {@code ResourceGroups_Delete} 200 or 202 as a long-running operation polled
 * through {@code Location}. What a client could have relied on keeps its old answer unless a
 * {@code parity-overrides} switch says otherwise:
 *
 * <ul>
 *   <li>always: tags and {@code managedBy} are kept, {@code PATCH} updates them, {@code HEAD} answers, and
 *       names match case-insensitively</li>
 *   <li>{@link EmulatorConfig#resourceGroupSemantics()}: a re-PUT is 200, and a {@code GET} of a missing group
 *       is {@code 404 ResourceGroupNotFound}; without it every PUT is 201 and a missing group is the generic
 *       {@code 404 ResourceNotFound}</li>
 *   <li>{@link EmulatorConfig#resourceGroupDelete()}: {@code DELETE} deletes every resource in the group,
 *       deepest first, through {@link ArmRouter#dispatchInternal} so each handler applies its own side effects,
 *       then answers 202 with a {@code Location} to poll and a short {@code Retry-After}; a missing group is
 *       {@code 404 ResourceGroupNotFound}. While the delete runs, a PUT or PATCH of a resource under the group
 *       is refused with {@code 409 ResourceGroupBeingDeleted}, so nothing created meanwhile outlives the
 *       group. Without it {@code DELETE} answers 200, deletes only the group, and
 *       answers 200 for a missing group too</li>
 * </ul>
 *
 * <p>The cascade runs before the 202 is sent, so the operation is complete by the first poll: the
 * {@code Location} answers 200 with an empty body, the shape Azure's own poll ends with. A resource that stays in
 * use, as a disk a VM in another group has attached does, blocks the delete as it does on Azure: the group and what
 * was left in it stay, and the poll answers {@code 409 ResourceGroupDeletionBlocked} naming it.
 */
@ApplicationScoped
public class ResourceGroupService {

    private static final Logger LOG = Logger.getLogger(ResourceGroupService.class);

    /** Seconds a client waits before polling a delete; short, because the operation is already complete. */
    static final String RETRY_AFTER_SECONDS = "1";

    /** Completed delete operations kept for polling; older ones are answered 404. */
    private static final int MAX_TRACKED_OPERATIONS = 1000;

    /** What Azure answers with {@code 400}, not {@code 409}, for a Network resource another one still uses. */
    private static final Set<String> IN_USE_CODES = Set.of("CannotDeleteNatGatewayAssociatedToSubnet",
        "PublicIPAddressCannotBeDeleted", "PublicIpPrefixInUseCannotBeDeleted");

    private final EmulatorConfig config;
    private final ResourceGroups groups;
    private final CloudDefaults defaults;
    private final Instance<ArmRouter> router;
    private final Instance<ResourceGroupCleanup> cleanups;
    private final boolean semantics;
    private final boolean azureDelete;

    /** Guarded by itself; operation id to the delete it ran, oldest first. */
    private final Map<String, CompletedDelete> completedDeletes = new LinkedHashMap<>();

    /** A delete's outcome as its poll answers it: the subscription it ran in, and its error when it failed. */
    private record CompletedDelete(String subscriptionId, Map<String, Object> error) {
    }

    @Inject
    public ResourceGroupService(EmulatorConfig config, ResourceGroups groups, Instance<ArmRouter> router,
                                Instance<ResourceGroupCleanup> cleanups, CloudDefaults defaults) {
        this.config = config;
        this.defaults = defaults;
        this.groups = groups;
        this.router = router;
        this.cleanups = cleanups;
        this.semantics = config.resourceGroupSemantics();
        this.azureDelete = config.resourceGroupDelete();
    }

    /** {@code GET subscriptions/{sub}/resourceGroups}. */
    public Response list(String subscriptionId) {
        return Response.ok(Map.of("value", groups.list(subscriptionId).stream().map(ResourceGroup::body).toList()))
            .build();
    }

    /**
     * One group's operations.
     *
     * @param resources the ids of every resource in the subscription, read only when a delete cascades
     */
    public Response handle(AzureRequest req, String method, String subscriptionId, String name,
                           Supplier<List<String>> resources) {
        return switch (method) {
            case "PUT" -> createOrUpdate(req, subscriptionId, name);
            case "GET" -> get(subscriptionId, name);
            case "HEAD" -> Response.status(groups.exists(subscriptionId, name) ? 204 : 404).build();
            case "PATCH" -> update(req, subscriptionId, name);
            case "DELETE" -> delete(req, subscriptionId, name, resources);
            default -> Response.status(405).build();
        };
    }

    /**
     * {@code GET subscriptions/{sub}/operationresults/{id}}: the poll of a delete, complete by the time it is
     * asked for.
     */
    public Response operationResult(String subscriptionId, String operationId) {
        CompletedDelete delete;
        synchronized (completedDeletes) {
            delete = completedDeletes.get(operationId);
        }
        if (delete == null || !delete.subscriptionId().equalsIgnoreCase(subscriptionId)) {
            return ArmErrors.notFound("Resource not found: operationresults/" + operationId);
        }
        if (delete.error() != null) {
            return Response.status(409).entity(Map.of("error", delete.error())).build();
        }
        return Response.ok().build();
    }

    private Response createOrUpdate(AzureRequest req, String subscriptionId, String name) {
        Map<String, Object> body = ArmJson.parseBodyLenient(req);
        ResourceGroup group = new ResourceGroup(subscriptionId, name,
            ArmJson.string(body, "location", defaultLocation(req)),
            tags(body.get("tags")), body.get("managedBy") instanceof String managedBy ? managedBy : null,
            ResourceGroup.SUCCEEDED);
        boolean created = groups.put(group);
        LOG.infov("ARM: {0} resource group {1}", created ? "created" : "updated", name);
        return Response.status(created || !semantics ? 201 : 200).entity(group.body()).build();
    }

    private Response get(String subscriptionId, String name) {
        return groups.get(subscriptionId, name)
            .map(group -> Response.ok(group.body()).build())
            .orElseGet(() -> ArmErrors.resourceGroupNotFound(name));
    }

    /** The default location of the cloud the request resolved to: the one an implicit group gets too. */
    private String defaultLocation(AzureRequest req) {
        return defaults.defaultLocation(req.scope());
    }

    /** {@code ResourceGroupPatchable}: {@code tags} and {@code managedBy} replace what they name; nothing else changes. */
    private Response update(AzureRequest req, String subscriptionId, String name) {
        Map<String, Object> body = ArmJson.parseBodyLenient(req);
        Optional<ResourceGroup> updated = groups.update(subscriptionId, name, group -> new ResourceGroup(
            group.subscriptionId(), group.name(), group.location(),
            body.get("tags") instanceof Map<?, ?> ? tags(body.get("tags")) : group.tags(),
            body.get("managedBy") instanceof String managedBy ? managedBy : group.managedBy(),
            group.provisioningState()));
        return updated.map(group -> Response.ok(group.body()).build())
            .orElseGet(() -> ArmErrors.resourceGroupNotFound(name));
    }

    private Response delete(AzureRequest req, String subscriptionId, String name, Supplier<List<String>> resources) {
        if (!azureDelete) {
            groups.remove(subscriptionId, name);
            cleanUp(subscriptionId, name);
            return Response.ok().build();
        }
        // Marked before the resources are listed: a write that would otherwise land between the listing and
        // the removal is refused by ResourceGroupRule, and one already running is waited for.
        if (!groups.beginDelete(subscriptionId, name)) {
            return ArmErrors.resourceGroupNotFound(name);
        }
        Map<String, Object> blocked;
        try {
            blocked = blocked(name, cascade(req, subscriptionId, name, resources.get()));
            if (blocked == null) {
                groups.remove(subscriptionId, name);
                cleanUp(subscriptionId, name);
            }
        } finally {
            groups.endDelete(subscriptionId, name);
        }
        String operationId = UUID.randomUUID().toString();
        record(operationId, new CompletedDelete(subscriptionId, blocked));
        String location = RequestUrls.resolveBaseUrl(req, config) + "/subscriptions/" + subscriptionId
            + "/operationresults/" + operationId + apiVersionQuery(req);
        return Response.status(202)
            .header("Location", location)
            .header("Retry-After", RETRY_AFTER_SECONDS)
            .build();
    }

    /** Tells every {@link ResourceGroupCleanup} the group is gone. */
    private void cleanUp(String subscriptionId, String name) {
        for (ResourceGroupCleanup cleanup : cleanups) {
            cleanup.resourceGroupDeleted(subscriptionId, name);
        }
    }

    /**
     * Deletes every resource in the group, the deepest ids first so a child goes before its parent. A resource
     * that is already gone (404) counts as deleted. One that answers 409 (or one of {@link #IN_USE_CODES}) is in
     * use by another resource, as a managed disk is while a VM has it attached, so it is tried again once a pass
     * has deleted something else, until a pass deletes nothing; the ones still in use then are returned with their
     * refusals, and block the group's delete, as they do on Azure. Any other failure is logged and the cascade goes
     * on.
     */
    private Map<ArmResourceId, Response> cascade(AzureRequest req, String subscriptionId, String name,
                                                 List<String> resourceIds) {
        Map<String, ArmResourceId> targets = new LinkedHashMap<>();
        for (String resourceId : resourceIds) {
            ArmResourceId.parse(resourceId)
                .filter(id -> subscriptionId.equalsIgnoreCase(id.subscriptionId()))
                .filter(id -> name.equalsIgnoreCase(id.resourceGroup()) && id.providerNamespace() != null)
                .ifPresent(id -> targets.putIfAbsent(id.canonicalKey(), id));
        }
        List<ArmResourceId> ordered = targets.values().stream()
            .sorted(Comparator.comparingInt(ResourceGroupService::depth).reversed()
                .thenComparing(ArmResourceId::canonicalKey))
            .toList();
        LOG.infov("ARM: deleting resource group {0} and its {1} resource(s)", name, ordered.size());
        List<ArmResourceId> pending = ordered;
        while (!pending.isEmpty()) {
            Map<ArmResourceId, Response> inUse = new LinkedHashMap<>();
            for (ArmResourceId id : pending) {
                Response answer = router.get().dispatchInternal("DELETE", id.id(), Map.of(), req);
                int status = answer.getStatus();
                if (status == 409 || refusedInUse(answer)) {
                    inUse.put(id, answer);
                } else if (status / 100 != 2 && status != 404) {
                    LOG.warnv("ARM: deleting {0} with resource group {1} answered {2}; going on", id.id(), name,
                        status);
                }
            }
            if (inUse.size() == pending.size()) {
                inUse.keySet().forEach(id -> LOG.warnv("ARM: deleting {0} with resource group {1} was refused, as "
                    + "it is in use; the group is kept", id.id(), name));
                return inUse;
            }
            pending = new ArrayList<>(inUse.keySet());
        }
        return Map.of();
    }

    /** Whether a delete's {@code 400} says the resource is in use, which most types answer with {@code 409}. */
    private static boolean refusedInUse(Response answer) {
        return answer.getStatus() == 400 && answer.getEntity() instanceof Map<?, ?> body
            && body.get("error") instanceof Map<?, ?> error
            && error.get("code") instanceof String code && IN_USE_CODES.contains(code);
    }

    /**
     * The error a delete that left {@code inUse} behind ends with, as Azure answers it: {@code
     * ResourceGroupDeletionBlocked}, naming each one and carrying its refusal; or null when nothing was left.
     */
    private static Map<String, Object> blocked(String name, Map<ArmResourceId, Response> inUse) {
        if (inUse.isEmpty()) {
            return null;
        }
        List<Map<String, Object>> details = new ArrayList<>();
        inUse.forEach((id, refusal) -> {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("target", id.id());
            detail.put("message", CoreJackson.jsonMapper().writeValueAsString(refusal.getEntity()));
            details.add(detail);
        });
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", "ResourceGroupDeletionBlocked");
        error.put("message", "Deletion of resource group '" + name + "' failed as resources with identifiers '"
            + String.join(",", inUse.keySet().stream().map(id -> id.typePath() + "/" + id.name()).toList())
            + "' could not be deleted. The provisioning state of the resource group will be rolled back. The "
            + "tracking Id is '" + UUID.randomUUID() + "'. Please check audit logs for more details.");
        error.put("details", details);
        return error;
    }

    private static int depth(ArmResourceId id) {
        return id.id().split("/").length;
    }

    private void record(String operationId, CompletedDelete delete) {
        synchronized (completedDeletes) {
            completedDeletes.put(operationId, delete);
            if (completedDeletes.size() > MAX_TRACKED_OPERATIONS) {
                completedDeletes.remove(completedDeletes.keySet().iterator().next());
            }
        }
    }

    private static String apiVersionQuery(AzureRequest req) {
        String apiVersion = req.queryParams() == null ? null : req.queryParams().get("api-version");
        return apiVersion == null || apiVersion.isBlank() ? "" : "?api-version=" + apiVersion;
    }

    private static Map<String, Object> tags(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return null;
        }
        Map<String, Object> tags = new LinkedHashMap<>();
        map.forEach((key, value) -> tags.put(String.valueOf(key), value));
        return tags;
    }
}
