package io.floci.az.services.vm;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.arm.ArmErrors;
import io.floci.az.core.arm.ArmJson;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.ArmResourceStore;
import io.floci.az.core.arm.ArmResources;
import io.floci.az.core.arm.ArmScope;
import io.floci.az.core.arm.StoreIndexSource;
import io.floci.az.core.directory.AzureDirectory;
import io.floci.az.services.vm.VmModels.VirtualMachine;
import io.floci.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * {@code Microsoft.SqlVirtualMachine/sqlVirtualMachines} (2023-10-01, the version azurerm uses): the record that
 * registers a virtual machine with the SQL IaaS Agent extension. The emulator keeps the record and the settings; no
 * SQL Server is run or configured. It is served here, not as a service of its own, because a SQL virtual machine is
 * named after its VM, is checked against it and is deleted with it.
 *
 * <p>Every refusal is one Azure answered the same request with. Azure answers a write it accepts while it is still
 * running, for minutes, and a delete with 202; the emulator finishes both first and answers the finished resource, as
 * {@link VmDisks} does.</p>
 *
 * <p>A SQL virtual machine is {@code LightWeight} until a write sends it settings, and {@code Full} from then on. Its
 * settings are answered only to a GET with {@code $expand=*}, and a PUT that leaves some out keeps them. The secrets
 * among them, and the storage account and vault they are for, are never answered, so they are not stored.</p>
 */
@ApplicationScoped
public class VmSqlVirtualMachines implements StoreIndexSource {

    static final String NAMESPACE = "Microsoft.SqlVirtualMachine";
    static final String TYPE = NAMESPACE + "/sqlVirtualMachines";
    private static final String VM_TYPE = "Microsoft.Compute/virtualMachines";
    private static final String GROUP_TYPE = NAMESPACE + "/sqlVirtualMachineGroups";
    /** Azure's marketplace publisher of SQL Server images: a VM made from one has its edition and offer from it. */
    private static final String SQL_PUBLISHER = "MicrosoftSQLServer";

    private static final String PROPERTIES = "properties";
    private static final String TAGS = "tags";
    private static final String VM_ID = "virtualMachineResourceId";
    private static final String GROUP_ID = "sqlVirtualMachineGroupResourceId";
    private static final String STATE = "provisioningState";
    private static final String LICENSE = "sqlServerLicenseType";
    private static final String MANAGEMENT = "sqlManagement";
    private static final String LEAST_PRIVILEGE = "leastPrivilegeMode";
    private static final String IMAGE_OFFER = "sqlImageOffer";
    private static final String IMAGE_SKU = "sqlImageSku";
    private static final String AUTOMATIC_UPGRADE = "enableAutomaticUpgrade";
    private static final String OS_TYPE = "osType";
    private static final String ENABLE = "enable";
    private static final String FREE_BENEFIT = "AHUB";
    private static final String FULL = "Full";
    private static final String NOT_SET = "NotSet";
    private static final String UNKNOWN = "Unknown";

    private static final String PATCHING = "autoPatchingSettings";
    private static final String BACKUP = "autoBackupSettings";
    private static final String KEY_VAULT = "keyVaultCredentialSettings";
    private static final String SERVER = "serverConfigurationsManagementSettings";
    private static final String STORAGE = "storageConfigurationSettings";
    private static final String ASSESSMENT = "assessmentSettings";
    private static final String CONNECTIVITY = "sqlConnectivityUpdateSettings";
    private static final String WORKLOAD = "sqlWorkloadTypeUpdateSettings";
    private static final String INSTANCE = "sqlInstanceSettings";
    private static final String COLLATION = "collation";
    private static final String STARTING_HOUR = "maintenanceWindowStartingHour";
    private static final String RETENTION = "retentionPeriod";
    /** The settings a write can send, in the order Azure answers them. */
    private static final List<String> SETTINGS = List.of(PATCHING, BACKUP, KEY_VAULT, SERVER, STORAGE, ASSESSMENT);
    /** The groups of server settings Azure answers, empty or not, in its order. */
    private static final List<String> SERVER_GROUPS = List.of(CONNECTIVITY, WORKLOAD, "sqlStorageUpdateSettings",
        "additionalFeaturesServerConfigurations", INSTANCE);
    /** The groups of storage settings Azure answers, empty or not, in its order. */
    private static final List<String> STORAGE_GROUPS = List.of("sqlDataSettings", "sqlLogSettings",
        "sqlTempDbSettings");
    /** The objects the settings above are made of, at any depth. */
    private static final Set<String> OBJECTS = Stream.of(SETTINGS, SERVER_GROUPS, STORAGE_GROUPS, List.of("schedule"))
        .flatMap(List::stream).collect(Collectors.toUnmodifiableSet());
    /** The members that are booleans in the spec, wherever they are; no name has another type elsewhere. */
    private static final Set<String> BOOLEANS = Set.of(AUTOMATIC_UPGRADE, ENABLE, "enableEncryption",
        "backupSystemDbs", "isRServicesEnabled", "isOptimizeForAdHocWorkloadsEnabled", "isLpimEnabled",
        "isIfiEnabled", "useStoragePool", "persistFolder", "sqlSystemDbOnDataDisk", "enableStorageConfigBlade",
        "runImmediately");
    /** The members that are 32-bit integers in the spec. */
    private static final Set<String> INTEGERS = Set.of(STARTING_HOUR, "maintenanceWindowDuration", RETENTION,
        "fullBackupStartTime", "fullBackupWindowHours", "logBackupFrequency", "port", "diskCount", "startingDeviceId",
        "maxDop", "minServerMemoryMB", "maxServerMemoryMB", "dataFileSize", "dataGrowth", "logFileSize", "logGrowth",
        "dataFileCount", "weeklyInterval", "monthlyOccurrence");
    /**
     * Members Azure takes and does not answer: the secrets, the logins they are for, and the storage account and vault,
     * which azurerm keeps from its configuration because no read has them.
     */
    private static final Set<String> NOT_ANSWERED = Set.of("storageAccountUrl", "storageAccessKey", "password",
        "azureKeyVaultUrl", "servicePrincipalName", "servicePrincipalSecret", "sqlAuthUpdateUserName",
        "sqlAuthUpdatePassword", "enableStorageConfigBlade");

    private static final List<String> LICENSES = List.of("PAYG", FREE_BENEFIT, "DR");
    private static final List<String> EDITIONS = List.of("Developer", "Express", "Standard", "Enterprise", "Web");
    /** The editions Azure does not take the Azure Hybrid Benefit for. */
    private static final Set<String> NO_BENEFIT = Set.of("Developer", "Express", "Web");
    private static final List<String> MANAGEMENT_MODES = List.of(FULL, "LightWeight", "NoAgent");
    private static final List<String> PRIVILEGE_MODES = List.of("Enabled", NOT_SET);
    private static final List<String> CONNECTIVITY_TYPES = List.of("LOCAL", "PRIVATE", "PUBLIC");
    private static final List<String> PATCH_DAYS = List.of("Everyday", "Monday", "Tuesday", "Wednesday", "Thursday",
        "Friday", "Saturday", "Sunday");

    private final EmulatorConfig config;
    private final AzureDirectory directory;
    private final ArmResourceStore<Map<String, Object>> sqlVms;

    @Inject
    public VmSqlVirtualMachines(EmulatorConfig config, StorageFactory factory, AzureDirectory directory) {
        this.config = config;
        this.directory = directory;
        this.sqlVms = ArmResourceStore.create(factory, "vm-sql-virtual-machines", TYPE, documentType(),
            document -> String.valueOf(document.get("id")), key -> false);
    }

    /** The VM service's lock on one VM, as the handler hands it over. */
    @FunctionalInterface
    interface VmLock {
        /** Runs an action on the VM {@code id}, when there is one, with no write or delete of it in progress. */
        Response locked(ArmResourceId id, Function<Optional<VirtualMachine>, Response> action);
    }

    /**
     * One request on the SQL virtual machines of {@code scope}.
     *
     * @param name the SQL virtual machine's name, or null for the collection
     */
    Response handle(AzureRequest req, String method, ArmScope scope, String name, VmLock vms) {
        if (name == null) {
            if (!"GET".equals(method)) {
                return methodNotAllowed();
            }
            return ok(Map.of("value", sqlVms.list(scope).stream().map(stored -> view(stored.value(), false)).toList()));
        }
        ArmResourceId id = ArmResourceId.parse(String.format("/subscriptions/%s/resourceGroups/%s/providers/%s/%s",
            scope.subscription(), scope.resourceGroup(), TYPE, name)).orElseThrow();
        return switch (method) {
            case "PUT" -> put(req, id, vms);
            case "GET" -> sqlVms.get(id)
                .map(stored -> ok(view(stored.value(), "*".equals(req.queryParams().get("$expand")))))
                .orElseGet(() -> notFound(id));
            case "PATCH" -> patch(req, id);
            case "DELETE" -> delete(id);
            default -> methodNotAllowed();
        };
    }

    /** {@code SqlVirtualMachines_CreateOrUpdate}, with its checks in the order Azure was seen to make them. */
    private Response put(AzureRequest req, ArmResourceId id, VmLock vms) {
        Map<String, Object> body;
        try {
            body = ArmJson.parseBodyStrict(req);
        } catch (ArmJson.InvalidBodyException e) {
            return invalidContent();
        }
        if (!(body.get("location") instanceof String location) || location.isBlank()) {
            return ArmErrors.error(400, "LocationRequired", "The location property is required for this definition.");
        }
        if (body.get(TAGS) != null && !(body.get(TAGS) instanceof Map<?, ?>)) {
            return invalidContent();
        }
        if (body.get(PROPERTIES) == null) {
            return ArmErrors.error(400, "InvalidParameterValue",
                "Invalid value given for parameter 'properties'. Specify a valid parameter value.");
        }
        if (!(body.get(PROPERTIES) instanceof Map<?, ?> sent)) {
            return invalidContent();
        }
        Response refused = linkRefused(id, ArmJson.cast(sent), VM_ID);
        if (refused == null) {
            refused = linkRefused(id, ArmJson.cast(sent), GROUP_ID);
        }
        if (refused != null) {
            return refused;
        }
        Map<String, Object> properties;
        try {
            properties = typed(ArmJson.cast(sent), "");
        } catch (MistypedException e) {
            return invalidSegment(e.member);
        }
        refused = unknownValue(properties);
        if (refused != null) {
            return refused;
        }
        if (blank(properties.get(VM_ID))) {
            return invalidArgument(VM_ID);
        }
        ArmResourceId vmId = ArmResourceId.parse((String) properties.get(VM_ID)).orElseThrow();
        if (!VM_TYPE.equalsIgnoreCase(vmId.typePath()) || vmId.name() == null) {
            return ArmErrors.error(400, "InvalidVmResourceIdParameterValue",
                "Invalid value given for virtual machine resource id. Specify a valid value.");
        }
        if (!vmId.name().equalsIgnoreCase(id.name())) {
            return ArmErrors.error(400, "MismatchSqlVmAndVmName", "SQL virtual machine name is not same as the virtual "
                + "machine name provided on VirtualMachineResourceId property.");
        }
        if (!id.resourceGroup().equalsIgnoreCase(vmId.resourceGroup())
                || !id.subscriptionId().equalsIgnoreCase(vmId.subscriptionId())) {
            return ArmErrors.error(400, "MismatchSqlVmAndVmRgName", "SQL virtual machine resource group name is not "
                + "same as the virtual machine resource group name provided on VirtualMachineResourceId property.");
        }
        return vms.locked(vmId, vm -> vm.map(found -> write(id, found, location, body.get(TAGS), properties))
            .orElseGet(() -> ArmErrors.error(404, "ResourceDoesNotExist",
                "Resource '" + properties.get(VM_ID) + "' does not exist.")));
    }

    private synchronized Response write(ArmResourceId id, VirtualMachine vm, String location, Object tags,
                                        Map<String, Object> sent) {
        if (!VmDiskEncryptionSets.sameLocation(location, vm.getLocation())) {
            return ArmErrors.error(400, "VmLocationMismatch",
                "Virtual machine location does not match the target region " + location + ".");
        }
        Map<String, Object> existing = sqlVms.get(id).map(ArmResourceStore.Stored::value).orElse(null);
        Map<String, Object> stored = existing == null ? Map.of() : ArmJson.cast(existing.get(PROPERTIES));
        Map<?, ?> image = sqlImage(vm);
        String license = known(LICENSES, sent.get(LICENSE))
            .orElse((String) stored.getOrDefault(LICENSE, image == null ? null : "PAYG"));
        if (license == null) {
            return ArmErrors.error(400, "SqlLicenseTypeMissing", "Please specify license type for Sql Virtual Machine. "
                + "The property is 'SqlServerLicenceType' and allowed values are PAYG, AHUB and DR.");
        }
        boolean full = FULL.equals(stored.get(MANAGEMENT)) || SETTINGS.stream().anyMatch(name -> sent.get(name) != null);
        Response refused = settingsRefused(sent);
        if (refused == null && !full && known(PRIVILEGE_MODES, sent.get(LEAST_PRIVILEGE)).filter("Enabled"::equals)
                .isPresent()) {
            refused = ArmErrors.error(400, "LeastPrivilegeModeEnableNotSupported", "Least Privilege mode is not "
                + "supported on LightWeight or NoAgent extension mode. Please upgrade the Sql IaaS Agent to Full mode.");
        }
        if (refused == null) {
            refused = groupRefused(id, sent);
        }
        if (refused == null && existing != null) {
            refused = updateRefused(existing, sent, license);
        }
        if (refused != null) {
            return refused;
        }
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put(VM_ID, stored.getOrDefault(VM_ID, sent.get(VM_ID)));
        properties.put(STATE, "Succeeded");
        Object offer = image == null ? sent.getOrDefault(IMAGE_OFFER, stored.get(IMAGE_OFFER))
            : String.valueOf(image.get("offer")).toUpperCase(Locale.ROOT);
        if (offer != null) {
            properties.put(IMAGE_OFFER, offer);
        }
        properties.put(LICENSE, license);
        properties.put(MANAGEMENT, full ? FULL : "LightWeight");
        properties.put(LEAST_PRIVILEGE, known(PRIVILEGE_MODES, sent.get(LEAST_PRIVILEGE))
            .orElse(full ? "Enabled" : (String) stored.getOrDefault(LEAST_PRIVILEGE, NOT_SET)));
        properties.put(IMAGE_SKU, image == null
            ? known(EDITIONS, sent.get(IMAGE_SKU)).orElse((String) stored.getOrDefault(IMAGE_SKU, UNKNOWN))
            : edition(image));
        for (String name : SETTINGS) {
            Object settings = sent.get(name) == null ? stored.get(name)
                : settings(name, ArmJson.cast(sent.get(name)), ArmJson.cast(stored.get(name)));
            if (settings != null) {
                properties.put(name, settings);
            }
        }
        properties.put(AUTOMATIC_UPGRADE, sent.get(AUTOMATIC_UPGRADE) != null ? sent.get(AUTOMATIC_UPGRADE)
            : stored.getOrDefault(AUTOMATIC_UPGRADE, true));
        properties.put(OS_TYPE, osType(vm));
        Map<String, Object> written = document(existing == null ? id.id() : String.valueOf(existing.get("id")),
            existing == null ? id.name() : String.valueOf(existing.get("name")), location, tags, properties);
        return Response.status(existing == null ? 201 : 200).entity(view(sqlVms.put(written).value(), false))
            .type(MediaType.APPLICATION_JSON).build();
    }

    /** {@code SqlVirtualMachines_Update}: the tags sent replace the stored ones. Azure takes no other change here. */
    private synchronized Response patch(AzureRequest req, ArmResourceId id) {
        Map<String, Object> body;
        try {
            body = ArmJson.parseBodyStrict(req);
        } catch (ArmJson.InvalidBodyException e) {
            return invalidContent();
        }
        Optional<ArmResourceStore.Stored<Map<String, Object>>> current = sqlVms.get(id);
        if (current.isEmpty()) {
            return notFound(id);
        }
        if (body.get(TAGS) == null) {
            return ArmErrors.error(400, "MissingPatchParameters",
                "Missing parameters for PATCH request. Approved values: tags, additionalVmPatch.");
        }
        if (!(body.get(TAGS) instanceof Map<?, ?>)) {
            return invalidContent();
        }
        Map<String, Object> stored = current.get().value();
        return ok(view(sqlVms.put(document(String.valueOf(stored.get("id")), String.valueOf(stored.get("name")),
            String.valueOf(stored.get("location")), body.get(TAGS), ArmJson.cast(stored.get(PROPERTIES)))).value(),
            false));
    }

    /** {@code SqlVirtualMachines_Delete}: 200 when there was one, 204 when there was none. The VM stays. */
    private synchronized Response delete(ArmResourceId id) {
        return sqlVms.delete(id).isPresent() ? Response.ok().build() : Response.noContent().build();
    }

    /** Deletes the SQL virtual machine of a VM that is being deleted, as Azure does. Called under the VM's lock. */
    synchronized void deleteOf(ArmResourceId vm) {
        sqlVms.deleteIf(document -> ArmResourceId.parse(String.valueOf(ArmJson.cast(document.get(PROPERTIES)).get(VM_ID)))
            .filter(named -> named.canonicalKey().equals(vm.canonicalKey())).isPresent());
    }

    // ── Refusals ───────────────────────────────────────────────────────────────

    /** A member whose value cannot be read as its type in the spec. */
    private static final class MistypedException extends Exception {
        private final String member;

        private MistypedException(String member) {
            super(member, null, false, false);
            this.member = member;
        }
    }

    /** The members sent with each value as its type in the spec, read as leniently as Azure reads them. */
    private static Map<String, Object> typed(Map<String, Object> sent, String path) throws MistypedException {
        Map<String, Object> members = new LinkedHashMap<>();
        for (Map.Entry<String, Object> member : sent.entrySet()) {
            String name = member.getKey();
            Object value = member.getValue();
            if (value != null && OBJECTS.contains(name)) {
                if (!(value instanceof Map<?, ?> nested)) {
                    throw new MistypedException(path + name);
                }
                value = typed(ArmJson.cast(nested), path + name + ".");
            } else if (value != null && BOOLEANS.contains(name)) {
                value = bool(value, path + name);
            } else if (value != null && INTEGERS.contains(name)) {
                value = integer(value, path + name);
            } else if (IMAGE_OFFER.equals(name) && value != null && !(value instanceof String)) {
                throw new MistypedException(path + name);
            }
            members.put(name, value);
        }
        return members;
    }

    /** Azure takes {@code "true"} and a number for a boolean, as its JSON reader does. */
    private static Boolean bool(Object value, String member) throws MistypedException {
        if (value instanceof Boolean known) {
            return known;
        }
        if (value instanceof Number number) {
            return number.doubleValue() != 0;
        }
        if ("true".equalsIgnoreCase(String.valueOf(value))) {
            return true;
        }
        if ("false".equalsIgnoreCase(String.valueOf(value))) {
            return false;
        }
        throw new MistypedException(member);
    }

    /** Azure takes a fraction for an integer, {@code 2.5} as 2, but nothing past 32 bits. */
    private static Integer integer(Object value, String member) throws MistypedException {
        if (value instanceof Number number) {
            double rounded = Math.rint(number.doubleValue());
            if (rounded == (int) rounded) {
                return (int) rounded;
            }
        } else if (value instanceof String text) {
            try {
                return Integer.valueOf(text.strip());
            } catch (NumberFormatException e) {
                throw new MistypedException(member);
            }
        }
        throw new MistypedException(member);
    }

    /** ARM's refusal of a linked resource id that is not a string, not an id or in a subscription it cannot find. */
    private Response linkRefused(ArmResourceId id, Map<String, Object> properties, String member) {
        Object sent = properties.get(member);
        if (blank(sent)) {
            return null;
        }
        String path = PROPERTIES + "." + member;
        if (!(sent instanceof String text)) {
            return VmDiskEncryptionSets.linkedIdType(TYPE + "/write", id.id(), path, sent);
        }
        Optional<ArmResourceId> linked = ArmResourceId.parse(text).filter(parsed -> parsed.subscriptionId() != null);
        if (linked.isEmpty()) {
            return ArmErrors.error(400, "LinkedInvalidPropertyId", "Property id '" + text + "' at path '" + path
                + "' is invalid. Expect fully qualified resource Id that start with '/subscriptions/{subscriptionId}' "
                + "or '/providers/{resourceProviderNamespace}/'.");
        }
        return VmDiskEncryptionSets.linkedSubscriptionRefused(directory, TYPE + "/write", id, linked.get());
    }

    /** The 400 for a value that is not one of its enum's, whatever its case, before the VM is looked up. */
    private static Response unknownValue(Map<String, Object> properties) {
        if (unknown(LICENSES, properties.get(LICENSE))) {
            return invalidSegment(LICENSE);
        }
        if (unknown(EDITIONS, properties.get(IMAGE_SKU))) {
            return invalidSegment(IMAGE_SKU);
        }
        if (unknown(MANAGEMENT_MODES, properties.get(MANAGEMENT))) {
            return invalidSegment(MANAGEMENT);
        }
        // Azure takes a number here, and changes nothing for it
        if (!(properties.get(LEAST_PRIVILEGE) instanceof Number)
                && unknown(PRIVILEGE_MODES, properties.get(LEAST_PRIVILEGE))) {
            return invalidSegment(LEAST_PRIVILEGE);
        }
        if (properties.get(SERVER) instanceof Map<?, ?> server && server.get(CONNECTIVITY) instanceof Map<?, ?> sql
                && unknown(CONNECTIVITY_TYPES, sql.get("connectivityType"))) {
            return invalidSegment(SERVER + "." + CONNECTIVITY + ".connectivityType");
        }
        return null;
    }

    /** The 400 for settings that are turned on with a member missing or out of its range. */
    private static Response settingsRefused(Map<String, Object> sent) {
        if (enabled(sent.get(PATCHING))) {
            Map<String, Object> patching = ArmJson.cast(sent.get(PATCHING));
            Object day = patching.get("dayOfWeek");
            if (blank(day)) {
                return invalidArgument("autoPatchingSettingsDayOfWeek");
            }
            if (unknown(PATCH_DAYS, day)) {
                return notInRange("autoPatchingSettingsDayOfWeek");
            }
            if (outside(patching.get(STARTING_HOUR), 0, 23)) {
                return notInRange("autoPatchingSettingsMaintenanceWindowStartingHour");
            }
        }
        if (enabled(sent.get(BACKUP))) {
            Map<String, Object> backup = ArmJson.cast(sent.get(BACKUP));
            if (blank(backup.get("storageAccountUrl"))) {
                return invalidArgument("autoBackupSettingsStorageAccountUrl");
            }
            if (outside(backup.get(RETENTION), 1, 90)) {
                return notInRange("autoBackupSettingsRetentionPeriod");
            }
        }
        if (enabled(sent.get(KEY_VAULT)) && blank(ArmJson.cast(sent.get(KEY_VAULT)).get("credentialName"))) {
            return invalidArgument("keyVaultCredentialSettingsCredentialName");
        }
        return null;
    }

    /** The 404 for a SQL virtual machine group, a type the emulator does not serve, so none ever exists. */
    private static Response groupRefused(ArmResourceId id, Map<String, Object> sent) {
        if (blank(sent.get(GROUP_ID))) {
            return null;
        }
        String group = (String) sent.get(GROUP_ID);
        String resourceGroup = ArmResourceId.parse(group).filter(parsed -> GROUP_TYPE.equalsIgnoreCase(parsed.typePath()))
            .map(ArmResourceId::resourceGroup).orElse(id.resourceGroup());
        return ArmErrors.error(404, "SubscriptionDoesNotHaveSqlVMGroupInResourceGroup", "Subscription '"
            + id.subscriptionId() + "' does not have SQL virtual machine group '" + group + "' in resource group '"
            + resourceGroup + "'.");
    }

    /**
     * The 400 for a change Azure does not make to a registered VM: a collation other than the one it was given, or the
     * Azure Hybrid Benefit for an edition that has none, which leaves the resource {@code Failed} until the next write.
     */
    private Response updateRefused(Map<String, Object> existing, Map<String, Object> sent, String license) {
        Map<String, Object> stored = ArmJson.cast(existing.get(PROPERTIES));
        Object collation = collation(sent);
        if (!blank(collation) && !collation.equals(collation(stored))) {
            return ArmErrors.error(400, "SqlServerSettingCollationNotAllowedToUpdate",
                "SQL Server collation is not allowed to be updated in manageability.");
        }
        if (FREE_BENEFIT.equals(license) && !FREE_BENEFIT.equals(stored.get(LICENSE))
                && NO_BENEFIT.contains(String.valueOf(stored.get(IMAGE_SKU)))) {
            Map<String, Object> failed = new LinkedHashMap<>(stored);
            failed.put(STATE, "Failed");
            Map<String, Object> document = new LinkedHashMap<>(existing);
            document.put(PROPERTIES, failed);
            sqlVms.put(document);
            return ArmErrors.error(400, "CannotConvertToFreeBenefit", "SQL Virtual Machine can only be converted to "
                + "AHUB when the edition of underlying SQL Server is 'Standard' or 'Enterprise'. For \"Web\", "
                + "\"Express\" or \"Developer\" edition, please specify the SqlServerLicenseType as PAYG.");
        }
        return null;
    }

    private static Object collation(Map<String, Object> properties) {
        return properties.get(SERVER) instanceof Map<?, ?> server && server.get(INSTANCE) instanceof Map<?, ?> instance
            ? instance.get(COLLATION) : null;
    }

    // ── Settings ───────────────────────────────────────────────────────────────

    /** The settings {@code name} as stored: what was sent, without what Azure does not answer, and Azure's defaults. */
    private static Map<String, Object> settings(String name, Map<String, Object> sent, Map<String, Object> stored) {
        return switch (name) {
            case SERVER -> serverSettings(sent, stored);
            case STORAGE -> storageSettings(sent, stored);
            default -> toggled(name, sent);
        };
    }

    /** Settings with an {@code enable}: only that when they are off. */
    private static Map<String, Object> toggled(String name, Map<String, Object> sent) {
        if (!enabled(sent)) {
            return off(name);
        }
        Map<String, Object> settings = answered(sent);
        if (PATCHING.equals(name)) {
            settings.putIfAbsent("additionalVmPatch", "WUMU");
        } else if (ASSESSMENT.equals(name)) {
            settings.putIfAbsent("runImmediately", false);
            settings.putIfAbsent("schedule", Map.of());
        }
        return settings;
    }

    private static Map<String, Object> off(String name) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put(ENABLE, false);
        if (ASSESSMENT.equals(name)) {
            settings.put("runImmediately", false);
            settings.put("schedule", Map.of());
        }
        return settings;
    }

    /**
     * Each group of server settings: the one sent, or the stored one. An update cannot change the collation, so the
     * stored one stays when the instance settings are sent without it.
     */
    private static Map<String, Object> serverSettings(Map<String, Object> sent, Map<String, Object> stored) {
        Map<String, Object> settings = new LinkedHashMap<>(stored == null ? Map.of() : stored);
        sent.forEach((group, value) -> {
            if (value instanceof Map<?, ?> values) {
                settings.put(group, answered(ArmJson.cast(values)));
            }
        });
        if (stored != null && stored.get(INSTANCE) instanceof Map<?, ?> instance && instance.get(COLLATION) != null) {
            Map<String, Object> kept = new LinkedHashMap<>(ArmJson.cast(settings.get(INSTANCE)));
            kept.putIfAbsent(COLLATION, instance.get(COLLATION));
            settings.put(INSTANCE, kept);
        }
        return settings;
    }

    /** Each member of the storage settings: the one sent, the stored one, or Azure's default. */
    private static Map<String, Object> storageSettings(Map<String, Object> sent, Map<String, Object> stored) {
        Map<String, Object> settings = new LinkedHashMap<>();
        STORAGE_GROUPS.forEach(group -> settings.put(group, Map.of()));
        settings.put("sqlSystemDbOnDataDisk", false);
        if (stored != null) {
            settings.putAll(stored);
        }
        settings.putAll(answered(sent));
        return settings;
    }

    /** The members sent, at any depth, without the null ones and those Azure does not answer. */
    private static Map<String, Object> answered(Map<String, Object> sent) {
        Map<String, Object> members = new LinkedHashMap<>();
        sent.forEach((member, value) -> {
            if (value != null && !NOT_ANSWERED.contains(member)) {
                members.put(member, value instanceof Map<?, ?> nested ? answered(ArmJson.cast(nested)) : value);
            }
        });
        return members;
    }

    /**
     * A stored document as Azure answers it: without its settings, or with every one of them when they are expanded and
     * the resource is {@code Full}. The workload type sent with the storage settings is answered in the server settings
     * too, where azurerm reads it.
     */
    private static Map<String, Object> view(Map<String, Object> document, boolean expanded) {
        Map<String, Object> stored = ArmJson.cast(document.get(PROPERTIES));
        Map<String, Object> properties = new LinkedHashMap<>(stored);
        SETTINGS.forEach(properties::remove);
        if (expanded && FULL.equals(stored.get(MANAGEMENT))) {
            Object upgrade = properties.remove(AUTOMATIC_UPGRADE);
            Object osType = properties.remove(OS_TYPE);
            for (String name : SETTINGS) {
                Object settings = stored.get(name);
                properties.put(name, switch (name) {
                    case SERVER -> expandedServer(ArmJson.cast(settings), ArmJson.cast(stored.get(STORAGE)));
                    case STORAGE -> settings == null ? storageSettings(Map.of(), null) : settings;
                    default -> settings == null ? off(name) : settings;
                });
            }
            properties.put(AUTOMATIC_UPGRADE, upgrade);
            properties.put(OS_TYPE, osType);
        }
        return document(String.valueOf(document.get("id")), String.valueOf(document.get("name")),
            String.valueOf(document.get("location")), document.get(TAGS), properties);
    }

    private static Map<String, Object> expandedServer(Map<String, Object> stored, Map<String, Object> storage) {
        Map<String, Object> settings = new LinkedHashMap<>();
        SERVER_GROUPS.forEach(group -> settings.put(group, Map.of()));
        if (storage != null && storage.get("storageWorkloadType") != null) {
            settings.put(WORKLOAD, Map.of("sqlWorkloadType", storage.get("storageWorkloadType")));
        }
        if (stored != null) {
            settings.putAll(stored);
        }
        return settings;
    }

    // ── The VM ─────────────────────────────────────────────────────────────────

    /** The VM's image when it is a marketplace SQL Server one, or null. */
    private static Map<?, ?> sqlImage(VirtualMachine vm) {
        return storageProfile(vm).get("imageReference") instanceof Map<?, ?> image
            && SQL_PUBLISHER.equalsIgnoreCase(String.valueOf(image.get("publisher"))) ? image : null;
    }

    /** The edition a marketplace image's sku names: {@code sqldev-gen2} is Developer, {@code standard} Standard. */
    private static String edition(Map<?, ?> image) {
        String sku = String.valueOf(image.get("sku")).toLowerCase(Locale.ROOT);
        String name = sku.startsWith("sql") ? sku.substring("sql".length()) : sku;
        if (name.startsWith("dev")) {
            return "Developer";
        }
        return EDITIONS.stream().filter(edition -> name.startsWith(edition.toLowerCase(Locale.ROOT))).findFirst()
            .orElse(UNKNOWN);
    }

    private static String osType(VirtualMachine vm) {
        boolean linux = storageProfile(vm).get("osDisk") instanceof Map<?, ?> disk
                && "Linux".equalsIgnoreCase(String.valueOf(disk.get(OS_TYPE)))
            || vm.getProperties() != null && vm.getProperties().get("osProfile") instanceof Map<?, ?> profile
                && profile.get("linuxConfiguration") != null;
        return linux ? "Linux" : "Windows";
    }

    private static Map<?, ?> storageProfile(VirtualMachine vm) {
        return vm.getProperties() != null && vm.getProperties().get("storageProfile") instanceof Map<?, ?> profile
            ? profile : Map.of();
    }

    // ── Values ─────────────────────────────────────────────────────────────────

    private static boolean enabled(Object settings) {
        return settings instanceof Map<?, ?> sent && Boolean.TRUE.equals(sent.get(ENABLE));
    }

    private static boolean blank(Object value) {
        return value == null || value instanceof String text && text.isBlank();
    }

    /** The spec's spelling of {@code sent}, matched ignoring case. */
    private static Optional<String> known(List<String> values, Object sent) {
        return sent instanceof String text ? values.stream().filter(text::equalsIgnoreCase).findFirst()
            : Optional.empty();
    }

    /** Whether something was sent that is none of {@code values}; azurerm sends an unset one as an empty string. */
    private static boolean unknown(List<String> values, Object sent) {
        return !blank(sent) && known(values, sent).isEmpty();
    }

    private static boolean outside(Object value, int first, int last) {
        return value instanceof Integer number && (number < first || number > last);
    }

    private static Map<String, Object> document(String id, String name, String location, Object tags,
                                                Map<String, Object> properties) {
        Map<String, Object> document = new LinkedHashMap<>();
        document.put(PROPERTIES, properties);
        document.put("location", location);
        if (tags != null) {
            document.put(TAGS, tags);
        }
        document.put("id", id);
        document.put("name", name);
        document.put("type", TYPE);
        return document;
    }

    // ── Index ──────────────────────────────────────────────────────────────────

    void clear() {
        sqlVms.clear();
    }

    @Override
    public boolean indexEnabled() {
        return config.services().vm().enabled();
    }

    /** SQL virtual machines joined the index after the default listings were pinned, so only the full one has them. */
    @Override
    public boolean inDefaultListing() {
        return false;
    }

    @Override
    public List<Map<String, Object>> indexEntries(ArmScope scope) {
        return sqlVms.list(scope).stream().map(stored -> ArmResources.indexEntry(stored.value())).toList();
    }

    // ── Responses ──────────────────────────────────────────────────────────────

    private static Response ok(Map<String, Object> body) {
        return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
    }

    private static Response methodNotAllowed() {
        return ArmErrors.error(405, "MethodNotAllowed", "Method not allowed");
    }

    private static Response invalidContent() {
        return ArmErrors.error(400, "InvalidRequestContent",
            "The request content was invalid and could not be deserialized.");
    }

    private static Response invalidArgument(String name) {
        return ArmErrors.error(400, "InvalidArgument", "Invalid argument '" + name + "'.");
    }

    private static Response notInRange(String name) {
        return ArmErrors.error(400, "ArgumentNotInRange", "Argument '" + name + "' not in range.");
    }

    /** Azure's 400 for a value outside its enum, which it calls a url segment. */
    private static Response invalidSegment(String member) {
        String target = "parameters.properties." + member;
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("details", List.of(Map.of("code", "InvalidResourceIdSegment", "message", "", "target", target)));
        error.put("code", "InvalidResourceIdSegment");
        error.put("message", "The '" + target + "' segment in the url is invalid.");
        return Response.status(400).entity(Map.of("error", error)).type(MediaType.APPLICATION_JSON).build();
    }

    /** ARM's 404, with the type in the case Azure was seen to spell it here. */
    private static Response notFound(ArmResourceId id) {
        return ArmErrors.notFound("The Resource '" + NAMESPACE + "/SqlVirtualMachines/" + id.name()
            + "' under resource group '" + id.resourceGroup() + "' was not found. For more details please go to "
            + "https://aka.ms/ARMResourceNotFoundFix");
    }

    @SuppressWarnings("unchecked")
    private static Class<Map<String, Object>> documentType() {
        return (Class<Map<String, Object>>) (Class<?>) Map.class;
    }
}
