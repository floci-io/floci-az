package io.floci.az.services.monitor.activitylog;

import io.floci.az.core.cloud.ScopeContext;
import io.floci.az.core.directory.AzureDirectory;
import io.floci.az.core.directory.Tenant;

import java.util.Locale;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which Activity Log a list operation reads: a subscription's; the tenant's, which holds only the entries generated
 * outside any subscription (management groups, the tenant root); or a management group's, the tenant entries
 * scoped to that group.
 *
 * @param subscriptionId    the subscription, for a subscription log
 * @param managementGroupId the group, for a management-group log
 * @param tenantId          the tenant whose entries a tenant or management-group log holds, or null for any
 */
public record ActivityLogScope(String subscriptionId, String managementGroupId, String tenantId) {

    private static final String VALUES = "providers/microsoft\\.insights/eventtypes/management/values";
    private static final Pattern TENANT = Pattern.compile("(?i)^/?" + VALUES + "/?$");
    /** The group id takes the management groups' own name grammar, so no other text reaches the query or nextLink. */
    private static final Pattern MANAGEMENT_GROUP = Pattern.compile(
            "(?i)^/?providers/microsoft\\.management/managementgroups/([A-Za-z0-9_()\\-.]{1,90})/" + VALUES + "/?$");
    private static final String MANAGEMENT_GROUPS = "/providers/microsoft.management/managementgroups/";

    public static ActivityLogScope subscription(String subscriptionId) {
        return new ActivityLogScope(subscriptionId, null, null);
    }

    public static ActivityLogScope tenant() {
        return new ActivityLogScope(null, null, null);
    }

    /**
     * The tenant or management-group scope a list path names, without its query string; empty for any other path,
     * a subscription's log included.
     */
    public static Optional<ActivityLogScope> outsideSubscriptions(String path) {
        int query = path.indexOf('?');
        String resource = query >= 0 ? path.substring(0, query) : path;
        if (TENANT.matcher(resource).matches()) {
            return Optional.of(tenant());
        }
        Matcher group = MANAGEMENT_GROUP.matcher(resource);
        return group.matches() ? Optional.of(new ActivityLogScope(null, group.group(1), null)) : Optional.empty();
    }

    /**
     * The tenant an entry outside any subscription belongs to, and whose log a caller reads: the token's tenant when
     * the directory holds it, else the default one, as the management-group hierarchy resolves it.
     */
    static String callerTenantId(AzureDirectory directory, ScopeContext scope) {
        String tokenTenantId = scope == null ? null : scope.tokenTenantId();
        return directory.tenant(tokenTenantId).map(Tenant::id).orElse(directory.defaultTenantId());
    }

    /** Whether this is the tenant's log, neither a subscription's nor a management group's. */
    boolean isTenant() {
        return subscriptionId == null && managementGroupId == null;
    }

    /** This scope, restricted to {@code tenantId}'s entries. */
    ActivityLogScope ofTenant(String tenantId) {
        return new ActivityLogScope(subscriptionId, managementGroupId, tenantId);
    }

    /** The entries this log holds. */
    Predicate<ActivityLogEvent> holds() {
        if (subscriptionId != null) {
            return event -> subscriptionId.equalsIgnoreCase(event.subscriptionId());
        }
        Predicate<ActivityLogEvent> tenant = event -> event.subscriptionId() == null
                && (tenantId == null || tenantId.equalsIgnoreCase(event.tenantId()));
        if (managementGroupId == null) {
            return tenant;
        }
        String prefix = MANAGEMENT_GROUPS + managementGroupId.toLowerCase(Locale.ROOT);
        return tenant.and(event -> {
            if (event.resourceId() == null) {
                return false;
            }
            String id = event.resourceId().toLowerCase(Locale.ROOT);
            return id.equals(prefix) || id.startsWith(prefix + "/");
        });
    }

    /** The list operation's path, for {@code nextLink}. */
    String path() {
        String values = "/providers/microsoft.insights/eventtypes/management/values";
        if (subscriptionId != null) {
            return "/subscriptions/" + subscriptionId + values;
        }
        return managementGroupId == null ? values
                : "/providers/Microsoft.Management/managementGroups/" + managementGroupId + values;
    }
}
