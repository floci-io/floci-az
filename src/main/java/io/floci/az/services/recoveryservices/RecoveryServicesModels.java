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

        Map<String, Object> toArm() {
            Map<String, Object> all = new LinkedHashMap<>(properties);
            all.put("protectedItemsCount", 0);
            return childBody(id, name, BACKUP_POLICIES, all);
        }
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
