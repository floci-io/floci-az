package io.floci.az.core.docker;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.cloud.CloudProfile;
import io.floci.az.core.cloud.CloudSuffix;
import io.floci.core.docker.FlociLabels;
import io.floci.core.docker.LabelAliases;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Central helper for Docker resource naming, labelling and child-container volume management.
 *
 * <p>Naming convention (shared across the Floci emulators): every emulator-created container
 * and volume is named {@code floci-az-[<namespace>-]<service>-<id>} and labelled so it is
 * attributable to exactly one emulator by name and by label. The prefix is owned here —
 * call sites pass bare {@code <service>-<id>} tokens, never the prefix.</p>
 *
 * <p>Volume storage modes:</p>
 * <ul>
 *   <li>Named-volume (default) — floci-az manages per-resource Docker named volumes.
 *       Active when {@code FLOCI_AZ_STORAGE_HOST_PERSISTENT_PATH} is not set to an absolute path.</li>
 *   <li>Host-path (legacy) — active when {@code host-persistent-path} is set to an absolute path;
 *       callers use bind-mounts to the specified directory instead.</li>
 * </ul>
 *
 * <p>Shared code: other Floci emulators have their own copy. Replace this one when floci-core has it, see
 * <a href="https://github.com/floci-io/floci-core/issues/48">floci-core#48</a>.
 */
public final class ContainerStorageHelper {

    private static final Logger LOG = Logger.getLogger(ContainerStorageHelper.class);

    static final String CLOUD = "az";
    static final String CONTAINER_PREFIX = "floci-" + CLOUD + "-";
    static final String LEGACY_PREFIX = "floci-";

    /** Cloud discriminator shared by every Floci emulator; its value is {@code az} here. */
    public static final String CLOUD_LABEL = FlociLabels.CLOUD;
    public static final String SERVICE_LABEL = FlociLabels.SERVICE;
    public static final String RESOURCE_ID_LABEL = FlociLabels.RESOURCE_ID;
    public static final String SUBSCRIPTION_LABEL = FlociLabels.key("subscription");
    public static final String RESOURCE_GROUP_LABEL = FlociLabels.key("resource-group");
    public static final String LOCATION_LABEL = FlociLabels.LOCATION;

    /**
     * New label key to the legacy key it replaces. Writers set only the new key; the container
     * create path stamps the legacy alias next to it with the same value, and readers resolve
     * through {@link #labelValue}. This is the only place a legacy key is spelled.
     */
    private static final Map<String, String> LEGACY_LABEL_ALIASES = Map.of(
            SERVICE_LABEL, "floci_service");
    private static final LabelAliases LABEL_ALIASES = new LabelAliases(LEGACY_LABEL_ALIASES, List.of());

    private ContainerStorageHelper() {}

    /**
     * Canonical volume/container name for a resource.
     * Uses {@code volumeId} when set; falls back to {@code fallbackId} for legacy resources.
     */
    public static String resourceName(EmulatorConfig config, String service, String volumeId, String fallbackId) {
        return dockerName(config, service + "-" + (volumeId != null ? volumeId : fallbackId));
    }

    /**
     * The configured resource namespace as one DNS label (lowercase letters, digits and hyphens, at most 63
     * characters), or empty when none is set: what a sidecar's host name carries so that two emulator
     * instances sharing a Docker network never answer to the same name.
     */
    public static String namespaceDnsLabel(EmulatorConfig config) {
        String label = resourceNamespace(config).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9-]+", "-");
        if (label.length() > 63) {
            label = label.substring(0, 63);
        }
        return label.replaceAll("^-+|-+$", "");
    }

    /**
     * The host name Azure gives a resource in its cloud, such as {@code <name>.redis.cache.windows.net} for a cache in
     * the public cloud, for the sidecar that backs it to answer to. These names are unique per cloud, so the suffix
     * keeps two clouds' resources of one name apart on a shared Docker network. A resource namespace goes between the
     * name and the suffix, so two emulator instances sharing that network never alias one name either; the CA's
     * constraints cover it as a subdomain. Empty for a cloud whose suffix the catalog does not settle.
     */
    public static Optional<String> azureHostName(EmulatorConfig config, String name, CloudProfile cloud,
                                                 CloudSuffix suffix) {
        String label = namespaceDnsLabel(config);
        String namespace = label.isEmpty() ? "" : label + ".";
        return cloud.suffix(suffix).map(zone -> name.toLowerCase(Locale.ROOT) + "." + namespace + zone);
    }

    /**
     * Prefixes {@code baseName} with {@code floci-az-} and the configured resource namespace.
     * Accepts already-prefixed names (current or legacy {@code floci-} prefix) and normalises
     * them, so the namespace always lands between the cloud token and the service token.
     */
    public static String dockerName(EmulatorConfig config, String baseName) {
        String base = stripPrefix(baseName);
        String namespace = resourceNamespace(config);
        if (namespace.isBlank()) {
            return CONTAINER_PREFIX + base;
        }
        return CONTAINER_PREFIX + namespace + "-" + base;
    }

    /**
     * Labels applied to every emulator-created container and volume:
     * {@code floci=true} (umbrella across all Floci emulators),
     * {@code floci_emulator=floci-az} (per-emulator discriminator), and
     * {@code floci_namespace} when a resource namespace is configured.
     */
    public static Map<String, String> defaultLabels(EmulatorConfig config) {
        return FlociLabels.defaultLabels(CLOUD, resourceNamespace(config));
    }

    /**
     * Labels tying a container to the emulated Azure resource it backs, merged into a container
     * spec's labels (never into {@link #defaultLabels}). The key set is shared with the other
     * Floci emulators; subscription, resource group and location are the Azure scope keys. A
     * {@code null} or blank value omits its key, so shared singletons pass no resource id.
     */
    public static Map<String, String> resourceIdentityLabels(String service, String resourceId,
                                                             String subscription, String resourceGroup,
                                                             String location) {
        Map<String, String> scope = new LinkedHashMap<>();
        scope.put(SUBSCRIPTION_LABEL, subscription);
        scope.put(RESOURCE_GROUP_LABEL, resourceGroup);
        scope.put(LOCATION_LABEL, location);
        return FlociLabels.identityLabels(CLOUD, service, resourceId, scope);
    }

    /** The new-key to legacy-key alias table. */
    public static Map<String, String> legacyLabelAliases() {
        return LEGACY_LABEL_ALIASES;
    }

    /**
     * Returns a copy of {@code labels} with the legacy alias of every aliased new key it carries,
     * set to the new key's value, so the two can never drift at the source.
     */
    public static Map<String, String> withLegacyAliases(Map<String, String> labels) {
        return LABEL_ALIASES.withLegacyAliases(labels);
    }

    /**
     * Reads a label by its new key, falling back to the legacy alias when the new key is absent,
     * so containers created before the new keys existed are still recognised.
     */
    public static String labelValue(Map<String, String> labels, String newKey) {
        return LABEL_ALIASES.labelValue(labels, newKey);
    }

    /**
     * True when {@code labels} carries both {@code newKey} and its legacy alias with different
     * values. Floci always writes them equal, so a disagreement means something else relabelled
     * the container; callers that act on the label leave such a container alone.
     */
    public static boolean legacyAliasDisagrees(Map<String, String> labels, String newKey) {
        if (labels == null) {
            return false;
        }
        String value = labels.get(newKey);
        String legacyValue = LABEL_ALIASES.legacyValue(labels, newKey);
        return value != null && legacyValue != null && !value.equals(legacyValue);
    }

    private static String stripPrefix(String baseName) {
        if (baseName.startsWith(CONTAINER_PREFIX)) {
            return baseName.substring(CONTAINER_PREFIX.length());
        }
        if (baseName.startsWith(LEGACY_PREFIX)) {
            return baseName.substring(LEGACY_PREFIX.length());
        }
        return baseName;
    }

    private static String resourceNamespace(EmulatorConfig config) {
        if (config == null || config.docker() == null || config.docker().resourceNamespace() == null) {
            return "";
        }
        return sanitizeNamePart(config.docker().resourceNamespace().orElse(""));
    }

    private static String sanitizeNamePart(String value) {
        String cleaned = value.trim().replaceAll("[^A-Za-z0-9_.-]+", "-");
        while (cleaned.startsWith("-")) {
            cleaned = cleaned.substring(1);
        }
        while (cleaned.endsWith("-")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        if (cleaned.equals(".") || cleaned.equals("..")) {
            return "";
        }
        return cleaned;
    }

    /**
     * Returns {@code true} when named-volume mode is active.
     * Returns {@code false} only when {@code host-persistent-path} is an absolute path,
     * indicating the caller should use a host bind-mount instead.
     */
    public static boolean isNamedVolumeMode(EmulatorConfig config) {
        return !config.storage().hostPersistentPath().startsWith("/");
    }

    /**
     * Returns whether the given volume should be removed on resource delete,
     * honouring the configured prune policy.
     *
     * - In {@code memory} storage mode: always prune (data cannot survive a restart anyway).
     * - In persistent modes: prune only when {@code prune-volumes-on-delete: true}.
     */
    public static boolean shouldPruneVolume(EmulatorConfig config) {
        return "memory".equals(config.storage().mode()) || config.storage().pruneVolumesOnDelete();
    }

    /**
     * Ensures the host data directory exists for host-path mode (absolute paths only).
     */
    public static void ensureHostDir(String hostDataPath) {
        try {
            Files.createDirectories(Path.of(hostDataPath));
        } catch (IOException e) {
            LOG.errorv("Failed to create data directory {0}: {1}", hostDataPath, e.getMessage());
        }
    }
}
