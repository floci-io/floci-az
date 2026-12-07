package io.floci.az.services.eventhub;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

/**
 * What floci-az stores for the {@code Microsoft.EventHub} management plane: namespaces, their shared access
 * authorization rules and their network rule set. The event hubs and consumer groups of a namespace are not served
 * through ARM yet; its broker keeps the ones {@code floci-az.services.event-hub.entities} configures.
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
     * A shared access authorization rule of a namespace ({@code AuthorizationRule}).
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
