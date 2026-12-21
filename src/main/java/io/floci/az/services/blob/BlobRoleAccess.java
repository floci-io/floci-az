package io.floci.az.services.blob;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.GlobalNameRegistry;
import io.floci.az.core.auth.BearerClaims;
import io.floci.az.core.cloud.CloudSuffix;
import io.floci.az.core.directory.AzureDirectory;
import io.floci.az.services.authorization.RoleAssignmentStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Map;

/** Direct principal grants for ordinary Blob and Data Lake reads and writes. */
@ApplicationScoped
public class BlobRoleAccess {
    private static final String READER = "2a2b9908-6ea1-4ae2-8e65-a410df84e7d1";
    private static final String CONTRIBUTOR = "ba92f5b4-2d11-453d-a403-e96b0029c9fe";

    private final GlobalNameRegistry names;
    private final AzureDirectory directory;
    private final RoleAssignmentStore assignments;

    @Inject
    public BlobRoleAccess(GlobalNameRegistry names, AzureDirectory directory, RoleAssignmentStore assignments) {
        this.names = names;
        this.directory = directory;
        this.assignments = assignments;
    }

    /** Called only after token signature, expiry and storage audience validation. */
    boolean permits(AzureRequest request, String container) {
        BearerClaims caller = BearerClaims.of(request);
        if (caller.oid() == null || caller.oid().isBlank() || request.scope() == null || container.isEmpty()) {
            return false;
        }
        String comp = request.queryParams().get("comp");
        String action = request.queryParams().get("action");
        if (comp != null && !switch (comp) {
            case "list", "block", "blocklist", "metadata", "properties", "appendblock", "page" -> true;
            default -> false;
        }) {
            return false;
        }
        if (action != null && !switch (action) {
            case "append", "flush", "getStatus", "setProperties" -> true;
            default -> false;
        }) {
            return false;
        }
        return permitsSource(request, caller, request.accountName(), container, request.method());
    }

    boolean permitsSource(AzureRequest request, BearerClaims caller, String account, String container, String method) {
        if (caller.oid() == null || caller.oid().isBlank() || request.scope() == null || container.isBlank()) {
            return false;
        }
        ArmResourceId owner = names.owner(request.scope().cloud(), CloudSuffix.BLOB, account)
                .orElse(null);
        if (owner == null || !directory.tenantOfSubscription(owner.subscriptionId())
                .equalsIgnoreCase(caller.claims().get("tid"))) {
            return false;
        }
        return assignments.all().stream().anyMatch(assignment ->
                grants(assignment, caller.oid(), owner, container, method));
    }

    static boolean grants(Map<String, Object> assignment, String oid, ArmResourceId account,
                          String container, String method) {
        if (!(assignment.get("properties") instanceof Map<?, ?> props)
                || !oid.equalsIgnoreCase(String.valueOf(props.get("principalId")))
                || props.get("condition") != null || !(props.get("scope") instanceof String scope)
                || !(props.get("roleDefinitionId") instanceof String role)) {
            return false;
        }
        String subscription = "/subscriptions/" + account.subscriptionId();
        String group = subscription + "/resourceGroups/" + account.resourceGroup();
        String target = account.id() + "/blobServices/default/containers/" + container;
        if (!scope.equalsIgnoreCase(subscription) && !scope.equalsIgnoreCase(group)
                && !scope.equalsIgnoreCase(account.id()) && !scope.equalsIgnoreCase(target)) {
            return false;
        }
        String prefix = subscription + "/providers/Microsoft.Authorization/roleDefinitions/";
        boolean contributor = role.equalsIgnoreCase(prefix + CONTRIBUTOR);
        return switch (method) {
            case "GET", "HEAD" -> contributor || role.equalsIgnoreCase(prefix + READER);
            case "PUT", "PATCH", "DELETE" -> contributor;
            default -> false;
        };
    }
}
