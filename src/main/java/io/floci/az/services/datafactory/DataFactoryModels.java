package io.floci.az.services.datafactory;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** What floci-az stores for Azure Data Factory. */
public final class DataFactoryModels {

    public static final String FACTORIES = "Microsoft.DataFactory/factories";
    public static final String INTEGRATION_RUNTIMES = FACTORIES + "/integrationRuntimes";
    public static final String MANAGED_VIRTUAL_NETWORKS = FACTORIES + "/managedVirtualNetworks";

    static final String API_VERSION = "2018-06-01";
    static final String SELF_HOSTED = "SelfHosted";
    static final String MANAGED = "Managed";

    private DataFactoryModels() {
    }

    /**
     * A {@code Microsoft.DataFactory/factories} resource.
     *
     * @param id         the resource id, in the casing of the PUT that created it
     * @param name       the factory name
     * @param location   the location, as the PUT that created the factory sent it
     * @param identity   the managed identity, or null when the factory has none
     * @param tags       the tags, or null when the last PUT of an existing factory sent none
     * @param properties the writable properties, as sent
     * @param createTime when the factory was created
     * @param etag       the ETag, without the quotes Azure puts inside the {@code eTag} value
     */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Factory(
            String id,
            String name,
            String location,
            Map<String, Object> identity,
            Map<String, Object> tags,
            Map<String, Object> properties,
            String createTime,
            String etag
    ) {

        /** Whether {@code other} holds the same configuration: no tags and an empty map of them are the same. */
        boolean sameConfiguration(Factory other) {
            return Objects.equals(identity, other.identity) && properties.equals(other.properties)
                    && Objects.requireNonNullElse(tags, Map.of()).equals(Objects.requireNonNullElse(other.tags, Map.of()));
        }

        Factory withEtag(String newEtag) {
            return new Factory(id, name, location, identity, tags, properties, createTime, newEtag);
        }

        Factory withProperties(Map<String, Object> newProperties) {
            return new Factory(id, name, location, identity, tags, newProperties, createTime, etag);
        }

        /** The body a write or a list answers. */
        Map<String, Object> toArm() {
            return toArm(false);
        }

        /** The body a read of the one factory answers, which alone carries the statistics and the trust mode. */
        Map<String, Object> toArmDetail() {
            return toArm(true);
        }

        private Map<String, Object> toArm(boolean detail) {
            Map<String, Object> all = new LinkedHashMap<>();
            all.put("provisioningState", "Succeeded");
            all.put("createTime", createTime);
            all.put("version", API_VERSION);
            if (detail) {
                Map<String, Object> statistics = new LinkedHashMap<>();
                statistics.put("totalResourceCount", 0);
                statistics.put("maxAllowedResourceCount", 0);
                statistics.put("factorySizeInGbUnits", 0);
                statistics.put("maxAllowedFactorySizeInGbUnits", 0);
                all.put("factoryStatistics", statistics);
            }
            all.putAll(properties);
            if (detail) {
                Map<String, Object> trustMode = new LinkedHashMap<>();
                trustMode.put("value", "Disabled");
                trustMode.put("editable", true);
                trustMode.put("isExplicitlySet", false);
                all.put("trustModeClaimForMi", trustMode);
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("name", name);
            body.put("id", id);
            body.put("type", FACTORIES);
            body.put("properties", all);
            body.put("eTag", "\"" + etag + "\"");
            body.put("location", location);
            if (identity != null) {
                body.put("identity", identity);
            }
            if (tags != null) {
                body.put("tags", tags);
            }
            return body;
        }
    }

    /**
     * An integration runtime. Its keys are stored with it and answered only by the key operations.
     *
     * @param id                the resource id
     * @param name              the runtime name, in the casing of the PUT that created it
     * @param properties        the properties, as sent
     * @param etag              the ETag
     * @param createTime        when the runtime was created
     * @param keyId             the id both authentication keys carry
     * @param authKey1          the secret of the first key
     * @param authKey2          the secret of the second key
     * @param taskQueueId       the task queue id its status answers
     * @param autoUpdate        whether a self-hosted runtime updates itself, {@code On} or {@code Off}
     * @param updateDelayOffset the time of day of that update, or null when none was set
     */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record IntegrationRuntime(
            String id,
            String name,
            Map<String, Object> properties,
            String etag,
            String createTime,
            String keyId,
            String authKey1,
            String authKey2,
            String taskQueueId,
            String autoUpdate,
            String updateDelayOffset
    ) {

        String type() {
            return String.valueOf(properties.get("type"));
        }

        IntegrationRuntime withProperties(Map<String, Object> newProperties, String newEtag) {
            return new IntegrationRuntime(id, name, newProperties, newEtag, createTime, keyId, authKey1, authKey2,
                    taskQueueId, autoUpdate, updateDelayOffset);
        }

        IntegrationRuntime withAuthKeys(String newAuthKey1, String newAuthKey2) {
            return new IntegrationRuntime(id, name, properties, etag, createTime, keyId, newAuthKey1, newAuthKey2,
                    taskQueueId, autoUpdate, updateDelayOffset);
        }

        IntegrationRuntime withUpdateSchedule(String newAutoUpdate, String newUpdateDelayOffset) {
            return new IntegrationRuntime(id, name, properties, etag, createTime, keyId, authKey1, authKey2,
                    taskQueueId, newAutoUpdate, newUpdateDelayOffset);
        }
    }

    /**
     * The managed virtual network of a factory, of which there is at most one, named {@code default}.
     *
     * @param id    the resource id
     * @param name  the network name
     * @param vNetId the id Azure generates for it
     * @param alias the name of the factory
     * @param etag  the ETag
     */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ManagedVirtualNetwork(String id, String name, String vNetId, String alias, String etag) {

        Map<String, Object> properties() {
            Map<String, Object> properties = new LinkedHashMap<>();
            properties.put("vNetId", vNetId);
            properties.put("preventDataExfiltration", false);
            properties.put("alias", alias);
            return properties;
        }
    }

    /** The body of a factory's child, whose id and type Azure answers with the child segment in lowercase. */
    static Map<String, Object> childBody(String id, String name, String type, Map<String, Object> properties,
                                         String etag) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", id);
        body.put("name", name);
        body.put("type", type);
        body.put("properties", properties);
        body.put("etag", etag);
        return body;
    }
}
