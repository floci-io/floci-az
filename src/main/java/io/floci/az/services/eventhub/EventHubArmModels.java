package io.floci.az.services.eventhub;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

/**
 * What floci-az stores for the {@code Microsoft.EventHub} management plane: namespaces with their network rule set,
 * event hubs with their consumer groups, and the shared access authorization rules of both.
 */
public final class EventHubArmModels {

    private EventHubArmModels() {
    }

    /**
     * A {@code Microsoft.EventHub/namespaces} resource.
     *
     * @param id         the resource id, in the casing of the PUT that created it
     * @param name       the namespace name, which is also the name of its broker namespace
     * @param location   the location in canonical form
     * @param tags       the tags
     * @param sku        the SKU as Azure answers it: {@code name}, {@code tier} and {@code capacity}
     * @param identity   the managed identity as sent, or null for none
     * @param properties the writable properties as the last PUT or PATCH left them
     * @param createdAt  when the namespace was created
     * @param updatedAt  when it was last written
     */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Namespace(
            String id,
            String name,
            String location,
            Map<String, Object> tags,
            Map<String, Object> sku,
            Map<String, Object> identity,
            Map<String, Object> properties,
            String createdAt,
            String updatedAt
    ) {
    }

    /**
     * A {@code Microsoft.EventHub/namespaces/eventhubs} resource.
     *
     * @param id                      the resource id, in the casing of the PUT that created it
     * @param name                    the hub name, which is also its name on the broker
     * @param partitionCount          how many partitions it has
     * @param cleanupPolicy           {@code Delete} or {@code Compact}
     * @param retentionHours          how long it keeps events, or null for a compacted hub
     * @param tombstoneRetentionHours how long a compacted hub keeps tombstones, or null when never sent
     * @param status                  the status as last sent
     * @param userMetadata            the user metadata, or null
     * @param captureDescription      the capture settings as sent, or null
     * @param createdAt               when it was created
     * @param updatedAt               when it was last written
     */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record EventHub(
            String id,
            String name,
            int partitionCount,
            String cleanupPolicy,
            Long retentionHours,
            Long tombstoneRetentionHours,
            String status,
            String userMetadata,
            Map<String, Object> captureDescription,
            String createdAt,
            String updatedAt
    ) {
    }

    /**
     * A {@code Microsoft.EventHub/namespaces/eventhubs/consumergroups} resource.
     *
     * @param id           the resource id, in the casing of the PUT that created it
     * @param name         the consumer group name
     * @param userMetadata the user metadata, or null
     * @param createdAt    when it was created
     * @param updatedAt    when it was last written
     */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ConsumerGroup(String id, String name, String userMetadata, String createdAt, String updatedAt) {
    }

    /**
     * A shared access authorization rule of a namespace or of an event hub ({@code AuthorizationRule}).
     *
     * @param id           the resource id, in the casing of the PUT that created it
     * @param name         the rule name
     * @param rights       the rights, each {@code Listen}, {@code Send} or {@code Manage}
     * @param primaryKey   the primary key, base64
     * @param secondaryKey the secondary key, base64
     */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AuthorizationRule(String id, String name, List<String> rights, String primaryKey,
                                    String secondaryKey) {

        public AuthorizationRule {
            rights = rights == null ? List.of() : List.copyOf(rights);
        }

        public AuthorizationRule withKeys(String primary, String secondary) {
            return new AuthorizationRule(id, name, rights, primary, secondary);
        }
    }

    /**
     * A namespace's network rule set as the last PUT sent its {@code properties}.
     *
     * @param id         the resource id
     * @param properties the properties as sent
     */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record NetworkRuleSet(String id, Map<String, Object> properties) {

        public NetworkRuleSet {
            properties = properties == null ? Map.of() : properties;
        }
    }
}
