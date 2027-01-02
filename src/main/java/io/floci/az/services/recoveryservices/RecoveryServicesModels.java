package io.floci.az.services.recoveryservices;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** What floci-az stores for Azure Backup. */
public final class RecoveryServicesModels {

    public static final String VAULTS = "Microsoft.RecoveryServices/vaults";
    public static final String BACKUP_POLICIES = VAULTS + "/backupPolicies";

    static final String CONTAINERS = VAULTS + "/backupFabrics/protectionContainers";
    public static final String PROTECTED_ITEMS = CONTAINERS + "/protectedItems";
    public static final String BACKUP_JOBS = VAULTS + "/backupJobs";

    private RecoveryServicesModels() {
    }

    /**
     * A {@code Microsoft.RecoveryServices/vaults} resource.
     *
     * @param id             the resource id, in the casing of the PUT that created it
     * @param name           the vault name
     * @param location       the location, as the PUT that created the vault sent it
     * @param identity       the managed identity; type {@code None} when one was sent, null when none ever was
     * @param tags           the tags, or null when none were sent
     * @param sku            the SKU, as sent
     * @param properties     the writable properties, with the defaults of a new vault
     * @param etag           the ETag
     * @param vmwareProvider the {@code vmwareToAzureProviderType} of the replication setting, or null when not set
     */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Vault(
            String id,
            String name,
            String location,
            Map<String, Object> identity,
            Map<String, Object> tags,
            Map<String, Object> sku,
            Map<String, Object> properties,
            String etag,
            String vmwareProvider
    ) {

        Vault withVmwareProvider(String provider) {
            return new Vault(id, name, location, identity, tags, sku, properties, etag, provider);
        }

        /** The body of the vault with only the properties {@code names}, as Azure answers it in some places. */
        Map<String, Object> toArm(List<String> names) {
            Map<String, Object> body = toArm((String) null);
            Map<String, Object> some = VaultProperties.answered(properties, null);
            some.keySet().retainAll(names);
            body.put("properties", some);
            return body;
        }

        /** The body Azure answers at {@code apiVersion}, which may be null. */
        Map<String, Object> toArm(String apiVersion) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("location", location);
            body.put("name", name);
            body.put("etag", etag);
            if (tags != null) {
                body.put("tags", tags);
            }
            if (identity != null) {
                body.put("identity", identity);
            }
            body.put("properties", VaultProperties.answered(properties, apiVersion));
            body.put("id", id);
            body.put("type", VAULTS);
            body.put("sku", sku);
            return body;
        }
    }

    /**
     * A backup policy of a vault.
     *
     * @param id         the resource id
     * @param name       the policy name, in the casing of the PUT that created it
     * @param properties the properties as Azure answers them, without the count of protected items
     */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BackupPolicy(String id, String name, Map<String, Object> properties) {

        Map<String, Object> toArm(int protectedItems) {
            Map<String, Object> all = new LinkedHashMap<>(properties);
            all.put("protectedItemsCount", protectedItems);
            return childBody(id, name, BACKUP_POLICIES, all);
        }
    }

    /**
     * A virtual machine a vault protects.
     *
     * @param id                 the resource id
     * @param vmId               the id of the machine
     * @param dataId             the number Azure answers as {@code protectedItemDataId}
     * @param state              the {@code protectionState}
     * @param policyName         the name of the policy, or null once protection was stopped
     * @param policyType         the type of the policy, which stays after protection was stopped
     * @param extendedProperties the disks to back up, as sent, or null when none ever were
     * @param deletedAt          when the item was deleted, in ISO-8601, or null while it is not
     * @param retentionDays      for how many days a deleted item is kept
     */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ProtectedItem(String id, String vmId, String dataId, String state, String policyName,
                                String policyType, Map<String, Object> extendedProperties, String deletedAt,
                                int retentionDays) {

        ProtectedItem stopped(String newState) {
            return new ProtectedItem(id, vmId, dataId, newState, null, policyType, extendedProperties, null, 0);
        }

        ProtectedItem deleted(String at, int days) {
            return new ProtectedItem(id, vmId, dataId, ProtectedItems.STOPPED, null, policyType, extendedProperties,
                    at, days);
        }
    }

    /**
     * What one write of a protected item did. It is both the job and the operation that started it.
     *
     * @param id          the resource id
     * @param operationId the name of the operation
     * @param itemId      the protected item
     * @param vmId        the machine
     * @param operation   the name of the job's operation, such as {@code ConfigureBackup}
     * @param time        when it ran, in ISO-8601
     * @param policyName  the policy it applied, or null when it applied none
     * @param errorCode   the code it failed with, or null when it did not fail
     */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BackupJob(String id, String operationId, String itemId, String vmId, String operation, String time,
                            String policyName, String errorCode) {
    }

    static Map<String, Object> childBody(String id, String name, String type, Map<String, Object> properties) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", id);
        body.put("name", name);
        body.put("type", type);
        body.put("properties", properties);
        return body;
    }
}
