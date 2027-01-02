package io.floci.az.services.recoveryservices;

import io.floci.az.core.arm.ArmJson;
import jakarta.ws.rs.core.Response;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** The {@code properties} of a vault: the defaults of a new one, what a write changes, and what Azure refuses. */
final class VaultProperties {

    private static final String PUBLIC_NETWORK_ACCESS = "publicNetworkAccess";
    private static final String MONITORING = "monitoringSettings";
    private static final String SECURITY = "securitySettings";
    private static final String IMMUTABILITY = "immutabilitySettings";
    private static final String SOFT_DELETE = "softDeleteSettings";
    private static final String SOURCE_SCAN = "sourceScanConfiguration";
    private static final String MULTI_USER = "multiUserAuthorization";
    private static final String REDUNDANCY = "redundancySettings";
    private static final String STORAGE_REDUNDANCY = "standardTierStorageRedundancy";
    private static final String CROSS_REGION_RESTORE = "crossRegionRestore";
    private static final String RESTORE = "restoreSettings";
    private static final String CROSS_SUBSCRIPTION = "crossSubscriptionRestoreSettings";
    private static final String CROSS_SUBSCRIPTION_STATE = "crossSubscriptionRestoreState";
    private static final String ENCRYPTION = "encryption";
    private static final String INFRASTRUCTURE_ENCRYPTION = "infrastructureEncryption";
    private static final String KEY_VAULT = "keyVaultProperties";
    private static final String KEK_IDENTITY = "kekIdentity";
    private static final String STATE = "state";
    private static final String USER_ASSIGNED = "userAssignedIdentity";

    private static final String ENABLED = "Enabled";
    private static final String DISABLED = "Disabled";
    private static final String LOCKED = "Locked";
    private static final String ALWAYS_ON = "AlwaysON";
    private static final String GEO_REDUNDANT = "GeoRedundant";
    private static final int DEFAULT_SOFT_DELETE_DAYS = 14;
    private static final int MAX_SOFT_DELETE_DAYS = 180;

    /** The settings a write can change. Everything else in {@code properties} is read-only or not modelled. */
    private static final List<String> WRITABLE =
            List.of(PUBLIC_NETWORK_ACCESS, MONITORING, SECURITY, REDUNDANCY, RESTORE, ENCRYPTION);
    /** The parts of the security settings a write can change. Azure accepts others and drops them. */
    private static final Set<String> WRITABLE_SECURITY = Set.of(SOFT_DELETE, IMMUTABILITY, SOURCE_SCAN);
    static final String COST_MANAGEMENT = "costManagementSettings";
    private static final String LAST_WITHOUT_COST_MANAGEMENT = "2025-08-01";
    /** The first api-version of the vault API whose spec has the source scan. */
    private static final String SOURCE_SCAN_SINCE = "2025-02-01";

    /** The properties a list of vaults answers. */
    static final List<String> LISTED = List.of("provisioningState", "privateEndpointStateForBackup",
            "privateEndpointStateForSiteRecovery", "secureScore", "bcdrSecurityLevel", PUBLIC_NETWORK_ACCESS, RESTORE);
    /** The properties the result of an operation answers. */
    static final List<String> IN_RESULT = List.of("provisioningState", "privateEndpointStateForBackup",
            "privateEndpointStateForSiteRecovery", REDUNDANCY);

    private VaultProperties() {
    }

    /** What a vault has before the PUT that creates it is applied. */
    static Map<String, Object> defaults() {
        Map<String, Object> softDelete = new LinkedHashMap<>();
        softDelete.put("softDeleteRetentionPeriodInDays", DEFAULT_SOFT_DELETE_DAYS);
        softDelete.put("softDeleteState", ALWAYS_ON);
        softDelete.put("enhancedSecurityState", ALWAYS_ON);
        Map<String, Object> redundancy = new LinkedHashMap<>();
        redundancy.put(STORAGE_REDUNDANCY, GEO_REDUNDANT);
        redundancy.put(CROSS_REGION_RESTORE, DISABLED);
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put(SECURITY, Map.of(SOFT_DELETE, softDelete, SOURCE_SCAN, Map.of(STATE, DISABLED)));
        properties.put(REDUNDANCY, redundancy);
        properties.put(RESTORE, Map.of(CROSS_SUBSCRIPTION, Map.of(CROSS_SUBSCRIPTION_STATE, ENABLED)));
        return properties;
    }

    /** {@code stored} with the writable settings of {@code sent} over it. A setting left out, or null, stays. */
    static Map<String, Object> merged(Map<String, Object> stored, Map<String, Object> sent) {
        Map<String, Object> merged = new LinkedHashMap<>(stored);
        for (String setting : WRITABLE) {
            Object value = sent.get(setting);
            if (value instanceof Map<?, ?> && (SECURITY.equals(setting) || REDUNDANCY.equals(setting))) {
                Map<String, Object> section = new LinkedHashMap<>(ArmJson.cast(stored.get(setting)));
                ArmJson.cast(value).forEach((key, part) -> {
                    if (part != null && (REDUNDANCY.equals(setting) || WRITABLE_SECURITY.contains(key))) {
                        section.put(key, switch (key) {
                            case SOFT_DELETE -> softDelete(section.get(key), part);
                            case SOURCE_SCAN -> over(section.get(key), part);
                            default -> part;
                        });
                    }
                });
                merged.put(setting, section);
            } else if (value != null) {
                merged.put(setting, value);
            }
        }
        return merged;
    }

    /** {@code sent} over {@code stored}. Azure keeps the state of a source scan sent as an empty object. */
    private static Map<String, Object> over(Object stored, Object sent) {
        Map<String, Object> merged = new LinkedHashMap<>(ArmJson.cast(stored));
        ArmJson.cast(sent).forEach((key, value) -> {
            if (value != null) {
                merged.put(key, value);
            }
        });
        return merged;
    }

    /** The Azure CLI writes {@code AlwaysOn}, and Azure answers {@code AlwaysON}. */
    private static Object softDelete(Object stored, Object sent) {
        if (!(sent instanceof Map<?, ?>)) {
            return sent;
        }
        Map<String, Object> merged = new LinkedHashMap<>(ArmJson.cast(stored));
        ArmJson.cast(sent).forEach((key, value) -> {
            if (value != null) {
                merged.put(key, alwaysOn(value) ? ALWAYS_ON : value);
            }
        });
        return merged;
    }

    private static boolean alwaysOn(Object state) {
        return state instanceof String text && ALWAYS_ON.equalsIgnoreCase(text);
    }

    /**
     * Why Azure refuses to apply {@code sent} to a vault that holds {@code stored}. Each refusal was recorded on its
     * own; their order is not.
     */
    static Optional<Response> invalid(Map<String, Object> stored, Map<String, Object> sent) {
        if (!readable(sent)) {
            return Optional.of(RecoveryServicesErrors.internalError());
        }
        Object access = sent.get(PUBLIC_NETWORK_ACCESS);
        if (access != null && !oneOf(access, ENABLED, DISABLED)) {
            return refuse("NetworkSettings");
        }
        if (sent.get(MONITORING) != null && !validMonitoring(sent.get(MONITORING))) {
            return refuse(MONITORING);
        }
        Optional<Response> redundancy = sent.get(REDUNDANCY) == null ? Optional.empty()
                : invalidRedundancy(ArmJson.cast(merged(stored, sent).get(REDUNDANCY)));
        if (redundancy.isPresent()) {
            return redundancy;
        }
        if (sent.get(RESTORE) != null && !oneOf(at(sent.get(RESTORE), CROSS_SUBSCRIPTION, CROSS_SUBSCRIPTION_STATE),
                ENABLED, DISABLED, "PermanentlyDisabled")) {
            // Not recorded: named after the settings, as for the others.
            return refuse(RESTORE);
        }
        Optional<Response> security = sent.get(SECURITY) == null ? Optional.empty()
                : invalidSecurity(stored, sent.get(SECURITY));
        return security.isPresent() || sent.get(ENCRYPTION) == null ? security
                : invalidEncryption(sent.get(ENCRYPTION));
    }

    /**
     * Whether the sections have the shape of the API. Azure answers {@code 500} to one that has not, except for the
     * security settings, which it refuses by name.
     */
    private static boolean readable(Map<String, Object> sent) {
        Object encryption = sent.get(ENCRYPTION);
        return objectOrNull(sent.get(MONITORING)) && objectOrNull(sent.get(REDUNDANCY))
                && objectOrNull(sent.get(RESTORE)) && objectOrNull(at(sent, RESTORE, CROSS_SUBSCRIPTION))
                && objectOrNull(encryption)
                && textOrNull(at(encryption, INFRASTRUCTURE_ENCRYPTION))
                && objectOrNull(at(encryption, KEY_VAULT)) && textOrNull(at(encryption, KEY_VAULT, "keyUri"))
                && objectOrNull(at(encryption, KEK_IDENTITY))
                && textOrNull(at(encryption, KEK_IDENTITY, USER_ASSIGNED))
                && booleanOrNull(at(encryption, KEK_IDENTITY, "useSystemAssignedIdentity"));
    }

    /** Azure misspells the first parameter. Whether the vault can reach the key is not checked. */
    private static Optional<Response> invalidEncryption(Object sent) {
        Object infrastructure = at(sent, INFRASTRUCTURE_ENCRYPTION);
        if (infrastructure != null && !oneOf(infrastructure, ENABLED, DISABLED)) {
            return refuse("infrastructionEncryption");
        }
        return at(sent, KEY_VAULT, "keyUri") instanceof String uri && !uri.isBlank() ? Optional.empty()
                : refuse("keyVaultUri");
    }

    private static boolean readableSecurity(Object sent) {
        Object scan = at(sent, SOURCE_SCAN);
        Object scanState = at(scan, STATE);
        Object identity = at(scan, "sourceScanIdentity");
        return sent instanceof Map<?, ?> && objectOrNull(at(sent, SOFT_DELETE))
                && objectOrNull(at(sent, IMMUTABILITY)) && textOrNull(at(sent, MULTI_USER))
                && objectOrNull(scan) && (scanState == null || oneOf(scanState, ENABLED, DISABLED, "Invalid"))
                && objectOrNull(identity) && textOrNull(at(identity, "operationIdentityType"))
                && textOrNull(at(identity, USER_ASSIGNED));
    }

    private static Optional<Response> invalidRedundancy(Map<String, Object> merged) {
        if (!oneOf(merged.get(STORAGE_REDUNDANCY), "LocallyRedundant", GEO_REDUNDANT, "ZoneRedundant")) {
            return refuse("RedundancySettings");
        }
        Object restore = merged.get(CROSS_REGION_RESTORE);
        if (!oneOf(restore, ENABLED, DISABLED)
                || ENABLED.equals(restore) && !GEO_REDUNDANT.equals(merged.get(STORAGE_REDUNDANCY))) {
            return refuse("CrossRegionRestore");
        }
        return Optional.empty();
    }

    /**
     * Azure refused a patch that sent only one of the classic alerts. Which of the parts it misses is not known, so
     * only a body without one of the two groups is refused.
     */
    private static boolean validMonitoring(Object sent) {
        for (String group : List.of("azureMonitorAlertSettings", "classicAlertSettings")) {
            if (!(at(sent, group) instanceof Map<?, ?> alerts)
                    || !alerts.values().stream().allMatch(state -> state == null || oneOf(state, ENABLED, DISABLED))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Soft delete cannot be turned off, and a change of it has to send both states and 14 to 180 days. That Azure
     * accepts one that does, in any case, is inferred from the Azure CLI, which sends {@code AlwaysOn} with every
     * vault it creates.
     */
    private static Optional<Response> invalidSecurity(Map<String, Object> stored, Object sent) {
        if (!readableSecurity(sent)) {
            return refuse(SECURITY);
        }
        Object softDelete = at(sent, SOFT_DELETE);
        if (softDelete != null) {
            Object state = at(softDelete, "softDeleteState");
            if (state != null && !alwaysOn(state) && !oneOf(state, "Invalid", ENABLED, DISABLED)) {
                return refuse(SECURITY);
            }
            if (!(at(softDelete, "softDeleteRetentionPeriodInDays") instanceof Integer days)
                    || days < DEFAULT_SOFT_DELETE_DAYS || days > MAX_SOFT_DELETE_DAYS) {
                return refuse("SoftDeleteRetentionPeriodInDays");
            }
            if (!alwaysOn(state)) {
                return refuse("SoftDeleteState");
            }
            if (!alwaysOn(at(softDelete, "enhancedSecurityState"))) {
                return refuse("EnhancedSecurityState");
            }
        }
        Object immutability = at(sent, IMMUTABILITY);
        if (immutability == null) {
            return Optional.empty();
        }
        Object state = at(immutability, STATE);
        String current = immutability(stored);
        // Inferred from the documented transitions: only an unlocked vault can be locked, and a lock is for good.
        boolean allowed = oneOf(state, DISABLED, "Unlocked", LOCKED)
                && (!LOCKED.equals(state) || !DISABLED.equals(current))
                && (!LOCKED.equals(current) || LOCKED.equals(state));
        return allowed ? Optional.empty() : refuse("ImmutabilitySettings.State");
    }

    /** Whether the write turns cross-region restore off, which Azure accepts and then fails to do. */
    static boolean disablesCrossRegionRestore(Map<String, Object> stored, Map<String, Object> sent) {
        return ENABLED.equals(at(stored, REDUNDANCY, CROSS_REGION_RESTORE))
                && DISABLED.equals(at(sent, REDUNDANCY, CROSS_REGION_RESTORE));
    }

    /**
     * Whether {@code sent} has settings {@code apiVersion} does not know. Azure refused them at 2025-08-01. The Azure
     * CLI sends them at 2026-07-01; they are not stored.
     */
    static boolean hasUnknownCostManagement(Map<String, Object> sent, String apiVersion) {
        return sent.get(COST_MANAGEMENT) != null && apiVersion != null
                && apiVersion.compareTo(LAST_WITHOUT_COST_MANAGEMENT) <= 0;
    }

    static boolean namesNetworkAccess(Map<String, Object> sent) {
        return sent.get(PUBLIC_NETWORK_ACCESS) != null;
    }

    static boolean immutable(Map<String, Object> stored) {
        return !DISABLED.equals(immutability(stored));
    }

    private static String immutability(Map<String, Object> stored) {
        return at(stored, SECURITY, IMMUTABILITY, STATE) instanceof String state ? state : DISABLED;
    }

    /** The properties as Azure answers them: the stored ones among those it computes. */
    static Map<String, Object> answered(Map<String, Object> stored, String apiVersion) {
        Map<String, Object> all = new LinkedHashMap<>();
        all.put("provisioningState", "Succeeded");
        all.put("privateEndpointStateForBackup", "None");
        all.put("privateEndpointStateForSiteRecovery", "None");
        all.put("backupStorageVersion", "Unassigned");
        all.put("secureScore", "Adequate");
        all.put("bcdrSecurityLevel", "Good");
        all.putAll(stored);
        Map<String, Object> security = new LinkedHashMap<>(ArmJson.cast(stored.get(SECURITY)));
        security.put(MULTI_USER, DISABLED);
        if (apiVersion != null && apiVersion.compareTo(SOURCE_SCAN_SINCE) < 0) {
            security.remove(SOURCE_SCAN);
        }
        all.put(SECURITY, security);
        return all;
    }

    /** The {@code backupconfig/vaultconfig} view of the soft delete settings. */
    static Map<String, Object> backupConfig(Map<String, Object> stored) {
        Map<String, Object> softDelete = ArmJson.cast(at(stored, SECURITY, SOFT_DELETE));
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("enhancedSecurityState", ALWAYS_ON);
        config.put("softDeleteFeatureState", softDelete.get("softDeleteState"));
        config.put("softDeleteRetentionPeriodInDays", softDelete.get("softDeleteRetentionPeriodInDays"));
        config.put("isSoftDeleteFeatureStateEditable", true);
        return config;
    }

    /** The {@code backupstorageconfig/vaultstorageconfig} view of the redundancy settings. */
    static Map<String, Object> storageConfig(Map<String, Object> stored) {
        Object redundancy = at(stored, REDUNDANCY, STORAGE_REDUNDANCY);
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("storageModelType", redundancy);
        config.put("storageType", redundancy);
        config.put("dedupState", DISABLED);
        config.put("xcoolState", DISABLED);
        config.put("storageTypeState", "Unlocked");
        config.put("crossRegionRestoreFlag", ENABLED.equals(at(stored, REDUNDANCY, CROSS_REGION_RESTORE)));
        return config;
    }

    /** The value at {@code path} under nested objects, or null when a step of it is missing. */
    static Object at(Object from, String... path) {
        Object value = from;
        for (String step : path) {
            value = value instanceof Map<?, ?> map ? map.get(step) : null;
        }
        return value;
    }

    private static boolean oneOf(Object value, String... allowed) {
        return value instanceof String text && List.of(allowed).contains(text);
    }

    private static boolean objectOrNull(Object value) {
        return value == null || value instanceof Map<?, ?>;
    }

    private static boolean textOrNull(Object value) {
        return value == null || value instanceof String;
    }

    private static boolean booleanOrNull(Object value) {
        return value == null || value instanceof Boolean;
    }

    private static Optional<Response> refuse(String parameter) {
        return Optional.of(RecoveryServicesErrors.invalidParameter(parameter));
    }
}
