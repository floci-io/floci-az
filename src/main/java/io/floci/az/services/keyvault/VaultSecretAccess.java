package io.floci.az.services.keyvault;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.auth.BearerClaims;
import io.floci.az.services.authorization.RoleAssignmentStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Map;

/** Direct, unconditional grants for the public cloud secrets data plane. */
@ApplicationScoped
public class VaultSecretAccess {
    private static final String USER = "4633458b-17de-408a-b874-0445c86b69e6";
    private static final String OFFICER = "b86a8fe4-44ce-4948-aee5-eccb2c155cd7";

    private final KeyVaultArmService vaults;
    private final RoleAssignmentStore assignments;

    @Inject
    public VaultSecretAccess(KeyVaultArmService vaults, RoleAssignmentStore assignments) {
        this.vaults = vaults;
        this.assignments = assignments;
    }

    static boolean acceptsAudience(String audience) {
        return "https://vault.azure.net".equals(audience) || "https://vault.azure.net/".equals(audience);
    }

    /** Called after signature, lifetime and audience checks. Deny unsupported operations by default. */
    boolean permits(AzureRequest request, String path, String method) {
        BearerClaims caller = BearerClaims.of(request);
        String tenant = caller.claims().get("tid");
        if (request.scope() == null || caller.oid() == null || caller.oid().isBlank()
                || tenant == null || tenant.isBlank()) {
            return false;
        }
        boolean active = path.equals("secrets") || path.startsWith("secrets/");
        if (!active && !path.equals("deletedsecrets") && !path.startsWith("deletedsecrets/")) {
            return false;
        }
        boolean read = active && "GET".equals(method);
        return vaults.rbacVault(request.scope().cloud(), request.accountName(), tenant)
                .filter(vault -> assignments.all().stream()
                        .anyMatch(grant -> grants(grant, caller.oid(), vault, read)))
                .isPresent();
    }

    private static boolean grants(Map<String, Object> assignment, String oid, ArmResourceId vault, boolean read) {
        if (!(assignment.get("properties") instanceof Map<?, ?> props)
                || !(props.get("principalId") instanceof String principal) || !oid.equalsIgnoreCase(principal)
                || props.get("condition") != null || !(props.get("scope") instanceof String scope)
                || !(props.get("roleDefinitionId") instanceof String role)) {
            return false;
        }
        String subscription = "/subscriptions/" + vault.subscriptionId();
        String group = subscription + "/resourceGroups/" + vault.resourceGroup();
        if (!scope.equalsIgnoreCase(subscription) && !scope.equalsIgnoreCase(group)
                && !scope.equalsIgnoreCase(vault.id())) {
            return false;
        }
        String prefix = subscription + "/providers/Microsoft.Authorization/roleDefinitions/";
        return role.equalsIgnoreCase(prefix + OFFICER) || (read && role.equalsIgnoreCase(prefix + USER));
    }
}
