package io.floci.az.services.recoveryservices;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.RequestUrls;
import io.floci.az.core.arm.ArmJson;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.ArmResourceStore;
import io.floci.az.core.arm.ArmScope;
import io.floci.az.services.recoveryservices.RecoveryServicesModels.BackupJob;
import io.floci.az.services.recoveryservices.RecoveryServicesModels.BackupPolicy;
import io.floci.az.services.recoveryservices.RecoveryServicesModels.ProtectedItem;
import io.floci.az.services.recoveryservices.RecoveryServicesModels.Vault;
import io.floci.az.services.vm.VmHandler;
import io.floci.az.services.vm.VmModels.VirtualMachine;
import io.floci.core.storage.StorageFactory;
import jakarta.ws.rs.core.Response;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The virtual machines the vaults protect, with their containers and jobs. Reads and writes of an item follow what
 * Azure was recorded to answer at api-version 2023-02-01, the lists at 2024-10-01.
 *
 * <p>No backup runs, so an item stays in the state Azure has before its first one, {@code IRPending}, and never gets a
 * recovery point. A write has ended when it is answered: its operation and its job are one stored record.
 */
final class ProtectedItems {

    static final String STOPPED = "ProtectionStopped";
    private static final String SUSPENDED = "BackupsSuspended";
    private static final String PENDING = "IRPending";

    private static final String VM_TYPE = "Microsoft.Compute/virtualMachines";
    private static final String FRIENDLY_NAME = "friendlyName";
    private static final String ITEM_TYPE = "itemType";
    private static final String CONFIGURE = "ConfigureBackup";

    private static final Pattern CONTAINER_NAME =
            Pattern.compile("iaasvmcontainer;iaasvmcontainerv2;([^;/]+);([^;/]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern ITEM_NAME =
            Pattern.compile("vm;iaasvmcontainerv2;([^;/]+);([^;/]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern FILTER = Pattern.compile("(\\w+)\\s+eq\\s+'([^']*)'");

    /** Seven fraction digits, as .NET writes a time. */
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSSS'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);

    private final ArmResourceStore<ProtectedItem> items;
    private final ArmResourceStore<BackupJob> jobs;
    private final VmHandler machines;
    private final EmulatorConfig config;

    ProtectedItems(StorageFactory storageFactory, String store, VmHandler machines, EmulatorConfig config) {
        this.items = ArmResourceStore.create(storageFactory, store, RecoveryServicesModels.PROTECTED_ITEMS,
                ProtectedItem.class, ProtectedItem::id, key -> false);
        this.jobs = ArmResourceStore.create(storageFactory, store, RecoveryServicesModels.BACKUP_JOBS,
                BackupJob.class, BackupJob::id, key -> false);
        this.machines = machines;
        this.config = config;
    }

    /** A machine as the names of its container and item spell it. */
    private record Names(String resourceGroup, String machine) {

        static Optional<Names> of(String container, String item) {
            Matcher containers = CONTAINER_NAME.matcher(container);
            Matcher items = ITEM_NAME.matcher(item);
            return containers.matches() && items.matches() && containers.group(1).equalsIgnoreCase(items.group(1))
                    && containers.group(2).equalsIgnoreCase(items.group(2))
                    ? Optional.of(new Names(items.group(1), items.group(2))) : Optional.empty();
        }

        static Names of(String vmId) {
            ArmResourceId id = ArmResourceId.parse(vmId).orElseThrow();
            return new Names(id.resourceGroup(), id.name());
        }

        String suffix() {
            return "iaasvmcontainerv2;" + resourceGroup + ";" + machine;
        }

        String containerId(Vault vault) {
            return vault.id() + "/backupFabrics/Azure/protectionContainers/IaasVMContainer;" + suffix();
        }

        String itemId(Vault vault) {
            return containerId(vault) + "/protectedItems/VM;" + suffix();
        }

        boolean name(ArmResourceId vm) {
            return VM_TYPE.equalsIgnoreCase(vm.typePath()) && resourceGroup.equalsIgnoreCase(vm.resourceGroup())
                    && machine.equalsIgnoreCase(vm.name());
        }
    }

    /** Serves the paths of a vault that are about protected machines; empty for any other. */
    Optional<Response> route(AzureRequest req, String method, Vault vault, List<String> tail,
                             Function<String, Optional<BackupPolicy>> policies) {
        String child = tail.get(2).toLowerCase(Locale.ROOT);
        if ("backupfabrics".equals(child)) {
            return routeFabric(req, method, vault, tail, policies);
        }
        if (tail.size() == 4 && "backupoperations".equals(child)) {
            return Optional.of(read(method, () -> status(vault, tail.get(3))));
        }
        if (tail.size() == 4 && "backupjobs".equals(child)) {
            return Optional.of(read(method, () -> jobs.get(ArmResourceId.parse(jobId(vault, tail.get(3))).orElseThrow())
                    .map(job -> RecoveryServicesArmService.ok(extendedBody(job.value())))
                    .orElseGet(RecoveryServicesErrors::jobNotFound)));
        }
        if (tail.size() != 3) {
            return Optional.empty();
        }
        return switch (child) {
            case "backupprotecteditems" -> Optional.of(read(method, () -> listItems(req, vault)));
            case "backupprotectioncontainers" -> Optional.of(read(method, () -> listContainers(req, vault)));
            case "backupprotectableitems" -> Optional.of(read(method, () -> listProtectable(req, vault)));
            // Nothing guards a vault here. The Azure CLI asks before it stops or deletes a protected item.
            case "backupresourceguardproxies" -> Optional.of(read(method,
                    () -> RecoveryServicesArmService.list(List.of())));
            case "backupjobs" -> Optional.of(read(method, () -> RecoveryServicesArmService.list(jobs(vault).stream()
                    .sorted(Comparator.comparing(BackupJob::time).reversed()).map(ProtectedItems::body).toList())));
            default -> Optional.empty();
        };
    }

    private Optional<Response> routeFabric(AzureRequest req, String method, Vault vault, List<String> tail,
                                           Function<String, Optional<BackupPolicy>> policies) {
        if (tail.size() == 5 && tail.get(4).equalsIgnoreCase("refreshContainers")) {
            return Optional.of("POST".equals(method) ? refresh(req, vault)
                    : RecoveryServicesArmService.methodNotAllowed());
        }
        if (tail.size() < 6) {
            return Optional.empty();
        }
        if (tail.size() == 6 && !tail.get(4).equalsIgnoreCase("protectionContainers")) {
            return refreshOperation(method, vault, tail);
        }
        if (!tail.get(4).equalsIgnoreCase("protectionContainers")) {
            return Optional.empty();
        }
        if (tail.size() == 6) {
            return Optional.of(read(method, () -> container(vault, tail.get(5))));
        }
        if (tail.size() < 8 || !tail.get(6).equalsIgnoreCase("protectedItems")) {
            return Optional.empty();
        }
        // Azure takes any name for the fabric.
        Optional<Names> names = Names.of(tail.get(5), tail.get(7));
        if (tail.size() == 8) {
            return Optional.of(switch (method) {
                case "GET" -> names.flatMap(name -> item(name.itemId(vault)))
                        .map(item -> RecoveryServicesArmService.ok(body(vault, item)))
                        .orElseGet(RecoveryServicesErrors::itemNotFound);
                case "PUT" -> names.map(name -> put(req, vault, name, policies))
                        .orElseGet(RecoveryServicesErrors::itemNameIncorrect);
                case "DELETE" -> names.flatMap(name -> item(name.itemId(vault)))
                        .map(item -> delete(req, vault, item)).orElseGet(() -> Response.noContent().build());
                default -> RecoveryServicesArmService.methodNotAllowed();
            });
        }
        String child = tail.get(8).toLowerCase(Locale.ROOT);
        if (tail.size() == 9 && "recoverypoints".equals(child)) {
            return Optional.of(read(method, () -> names.flatMap(name -> item(name.itemId(vault))).isEmpty()
                    ? RecoveryServicesErrors.itemNotFound() : RecoveryServicesArmService.list(List.of())));
        }
        if (tail.size() == 10 && "operationsstatus".equals(child)) {
            return Optional.of(read(method, () -> status(vault, tail.get(9))));
        }
        if (tail.size() == 10 && "operationresults".equals(child)) {
            return Optional.of(read(method, () -> result(vault, tail.get(9))));
        }
        return Optional.empty();
    }

    private static Response read(String method, Supplier<Response> answer) {
        return "GET".equals(method) ? answer.get() : RecoveryServicesArmService.methodNotAllowed();
    }

    // ── Writes ───────────────────────────────────────────────────────────────

    /**
     * {@code ProtectedItems_CreateOrUpdate}. What Azure refuses at once, this does too; the rest ends as a failed
     * operation. Each refusal was recorded on its own; their order is not.
     */
    private Response put(AzureRequest req, Vault vault, Names names,
                         Function<String, Optional<BackupPolicy>> policies) {
        Map<String, Object> sent = ArmJson.cast(ArmJson.parseBodyStrict(req).get("properties"));
        if (!VM_TYPE.equalsIgnoreCase(text(sent, "protectedItemType"))) {
            return RecoveryServicesErrors.invalidProtectionRequest();
        }
        String source = text(sent, "sourceResourceId");
        Optional<ArmResourceId> vmId = ArmResourceId.parse(source).filter(id -> source.startsWith("/"));
        if (!source.isEmpty() && vmId.isEmpty()) {
            return RecoveryServicesErrors.sourceNotAnId(source);
        }
        Optional<ProtectedItem> stored = item(names.itemId(vault));
        boolean deleted = stored.isPresent() && stored.get().deletedAt() != null;
        if (Boolean.TRUE.equals(sent.get("isRehydrate"))) {
            if (!deleted) {
                return RecoveryServicesErrors.itemNotDeleted();
            }
            // Inferred: another vault may have protected the machine since.
            return registeredElsewhere(vault, stored.get().vmId())
                    ? RecoveryServicesErrors.registeredWithAnotherVault()
                    : write(req, vault, stored.get().stopped(STOPPED), "Undelete");
        }
        if (deleted) {
            return RecoveryServicesErrors.itemDeleted();
        }
        String state = text(sent, "protectionState");
        if (stored.isPresent() && (STOPPED.equals(state) || SUSPENDED.equals(state))) {
            return stop(req, vault, stored.get(), state);
        }
        String policyId = text(sent, "policyId");
        if (policyId.isEmpty()) {
            return RecoveryServicesErrors.invalidProtectionRequest();
        }
        if (!policyId.startsWith("/")) {
            return RecoveryServicesErrors.invalidRequestParameter();
        }
        if (vmId.isEmpty() || !names.name(vmId.get())) {
            return RecoveryServicesErrors.invalidInput();
        }
        // Azure looks for the name alone: an id that names another vault finds the policy of this one.
        Optional<BackupPolicy> policy = policies.apply(policyId.substring(policyId.lastIndexOf('/') + 1));
        if (policy.isEmpty()) {
            return RecoveryServicesErrors.policyToDeleteNotFound();
        }
        if (!BackupPolicyRules.VM.equals(policy.get().properties().get(BackupPolicyRules.MANAGEMENT_TYPE))) {
            return RecoveryServicesErrors.policyForAnotherProvider();
        }
        if (registeredElsewhere(vault, vmId.get().id())) {
            return RecoveryServicesErrors.registeredWithAnotherVault();
        }
        if (VaultProperties.immutable(vault.properties()) && stored.map(ProtectedItem::policyName).flatMap(policies)
                .filter(old -> BackupPolicyRules.keepsLess(old.properties(), policy.get().properties())).isPresent()) {
            // Documented; the message, recorded for a policy, names the protection too.
            return RecoveryServicesErrors.retentionReduced();
        }
        return configure(req, vault, names, vmId.get(), sent, stored, policy.get());
    }

    /** What Azure finds out only after it accepted the write. The order of these checks is inferred. */
    private Response configure(AzureRequest req, Vault vault, Names names, ArmResourceId vmId,
                               Map<String, Object> sent, Optional<ProtectedItem> stored, BackupPolicy policy) {
        String itemId = names.itemId(vault);
        Optional<VirtualMachine> machine = machines.machine(vmId);
        if (machine.isEmpty()) {
            return finish(req, vault, itemId, vmId.id(), CONFIGURE, policy.name(), BackupFailure.VM_NOT_FOUND);
        }
        VirtualMachine vm = machine.get();
        if (!RecoveryServicesArmService.sameLocation(req, vault.location(), vm.getLocation())) {
            return finish(req, vault, itemId, vm.armId(), CONFIGURE, policy.name(), BackupFailure.OTHER_REGION);
        }
        String type = String.valueOf(policy.properties().get("policyType"));
        boolean enhanced = stored.isPresent() && "V2".equals(stored.get().policyType());
        if (enhanced && !"V2".equals(type)) {
            return finish(req, vault, itemId, vm.armId(), CONFIGURE, policy.name(), BackupFailure.TO_STANDARD_POLICY);
        }
        // Settings a write leaves out stay; an empty object clears them.
        Map<String, Object> extended = sent.get("extendedProperties") instanceof Map<?, ?> value
                ? ArmJson.cast(value) : stored.map(ProtectedItem::extendedProperties).orElse(null);
        if (!attached(vm, VaultProperties.at(extended, "diskExclusionProperties"))) {
            return finish(req, vault, itemId, vm.armId(), CONFIGURE, policy.name(), BackupFailure.DISKS);
        }
        String dataId = stored.map(ProtectedItem::dataId)
                .orElseGet(() -> String.valueOf(ThreadLocalRandom.current().nextLong(100_000_000_000_000L,
                        1_000_000_000_000_000L)));
        ProtectedItem item = new ProtectedItem(stored.map(ProtectedItem::id).orElse(itemId), vm.armId(), dataId,
                PENDING, policy.name(), type, extended, null, 0);
        items.put(item);
        return finish(req, vault, item.id(), item.vmId(), stored.isPresent() && !enhanced && "V2".equals(type)
                ? "MigrateToEnhancedPolicy" : CONFIGURE, policy.name(), null);
    }

    /** Whether the machine has a data disk at every LUN the settings list. Settings without a list are refused. */
    private static boolean attached(VirtualMachine vm, Object exclusion) {
        if (exclusion == null) {
            return true;
        }
        if (!(VaultProperties.at(exclusion, "diskLunList") instanceof List<?> luns)) {
            return false;
        }
        List<Object> found = new ArrayList<>();
        if (VaultProperties.at(vm.getProperties(), "storageProfile", "dataDisks") instanceof List<?> disks) {
            disks.forEach(disk -> found.add(VaultProperties.at(disk, "lun")));
        }
        return found.containsAll(luns);
    }

    /**
     * Ends the backups and keeps the item. Azure refuses {@code BackupsSuspended} unless the vault is immutable, with
     * the message it has for one that is.
     */
    private Response stop(AzureRequest req, Vault vault, ProtectedItem item, String state) {
        if (SUSPENDED.equals(state) && !VaultProperties.immutable(vault.properties())) {
            return RecoveryServicesErrors.deniedOnImmutableItem();
        }
        return write(req, vault, item.stopped(state), "DisableBackup");
    }

    /**
     * {@code ProtectedItems_Delete}: the item is kept as deleted for as long as the vault says, also when it has no
     * recovery point. That an immutable vault refuses it is documented; its answer is inferred.
     */
    private Response delete(AzureRequest req, Vault vault, ProtectedItem item) {
        if (item.deletedAt() != null) {
            return finish(req, vault, item.id(), item.vmId(), "DeleteBackupData", null, null);
        }
        if (VaultProperties.immutable(vault.properties())) {
            return RecoveryServicesErrors.deniedOnImmutableItem();
        }
        Object days = VaultProperties.backupConfig(vault.properties()).get("softDeleteRetentionPeriodInDays");
        return write(req, vault, item.deleted(Instant.now().toString(), ((Number) days).intValue()),
                "DeleteBackupData");
    }

    private Response write(AzureRequest req, Vault vault, ProtectedItem item, String operation) {
        items.put(item);
        return finish(req, vault, item.id(), item.vmId(), operation, null, null);
    }

    /** Stores the job of a write and answers {@code 202} with its operation. */
    private Response finish(AzureRequest req, Vault vault, String itemId, String vmId, String operation,
                            String policyName, BackupFailure failure) {
        BackupJob job = jobs.put(new BackupJob(jobId(vault, UUID.randomUUID().toString()), UUID.randomUUID().toString(),
                itemId, vmId, operation, Instant.now().toString(), policyName,
                failure == null ? null : failure.code())).value();
        String version = RecoveryServicesArmService.apiVersion(req);
        String query = "?api-version=" + (version == null ? "2023-02-01" : version);
        String item = RequestUrls.resolveBaseUrl(req, config) + itemId;
        return Response.status(202)
                .header("Azure-AsyncOperation", item + "/operationsStatus/" + job.operationId() + query)
                .header("Location", item + "/operationResults/" + job.operationId() + query)
                .header("Retry-After", RecoveryServicesArmService.RETRY_AFTER_SECONDS).build();
    }

    // ── Operations and jobs ──────────────────────────────────────────────────

    private Optional<BackupJob> operation(Vault vault, String operationId) {
        return jobs(vault).stream().filter(job -> job.operationId().equalsIgnoreCase(operationId)).findFirst();
    }

    private static String operationId(Vault vault, List<String> tail) {
        return vault.id() + "/" + String.join("/", tail.subList(2, tail.size()));
    }

    /** Azure answers the name of the operation as its id. */
    private Response status(Vault vault, String operationId) {
        Optional<BackupJob> found = operation(vault, operationId);
        if (found.isEmpty()) {
            return RecoveryServicesErrors.invalidInput();
        }
        BackupJob job = found.get();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", job.operationId());
        body.put("name", job.operationId());
        body.put("status", job.errorCode() == null ? "Succeeded" : "Failed");
        body.put("startTime", time(job.time()));
        body.put("endTime", time(job.time()));
        if (job.errorCode() == null) {
            Map<String, Object> properties = new LinkedHashMap<>();
            properties.put("objectType", "OperationStatusJobExtendedInfo");
            properties.put("jobId", lastSegment(job.id()));
            body.put("properties", properties);
        } else {
            body.put("error", BackupFailure.of(job.errorCode()).error());
        }
        return RecoveryServicesArmService.ok(body);
    }

    /** The item, {@code 204} after a delete, or the error the operation failed with. */
    private Response result(Vault vault, String operationId) {
        Optional<BackupJob> found = operation(vault, operationId);
        if (found.isEmpty()) {
            return RecoveryServicesErrors.invalidInput();
        }
        BackupJob job = found.get();
        if (job.errorCode() != null) {
            return Response.status(400).entity(Map.of("error", BackupFailure.of(job.errorCode()).resultError()))
                    .type("application/json").build();
        }
        return item(job.itemId()).filter(item -> item.deletedAt() == null)
                .map(item -> RecoveryServicesArmService.ok(body(vault, item)))
                .orElseGet(() -> Response.noContent().build());
    }

    private List<BackupJob> jobs(Vault vault) {
        return jobs.under(ArmResourceId.parse(vault.id()).orElseThrow()).stream().map(ArmResourceStore.Stored::value)
                .toList();
    }

    private static Map<String, Object> body(BackupJob job) {
        Names names = Names.of(job.vmId());
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("jobType", "AzureIaaSVMJob");
        properties.put("containerName", names.suffix());
        properties.put("duration", "PT0S");
        if (job.errorCode() != null) {
            properties.put("errorDetails", List.of(BackupFailure.of(job.errorCode()).details()));
        }
        properties.put("virtualMachineVersion", "Compute");
        properties.put("entityFriendlyName", names.machine());
        properties.put("backupManagementType", BackupPolicyRules.VM);
        properties.put("operation", job.operation());
        properties.put("status", job.errorCode() == null ? "Completed" : "Failed");
        properties.put("startTime", time(job.time()));
        properties.put("endTime", time(job.time()));
        properties.put("activityId", job.operationId());
        return RecoveryServicesModels.childBody(job.id(), lastSegment(job.id()), RecoveryServicesModels.BACKUP_JOBS,
                properties);
    }

    /** One job has more than the list answers. What its bag holds for a job without a policy is inferred. */
    private static Map<String, Object> extendedBody(BackupJob job) {
        Map<String, Object> bag = new LinkedHashMap<>();
        bag.put("VM Name", Names.of(job.vmId()).machine());
        if (job.policyName() != null) {
            bag.put("Policy Name", job.policyName());
        }
        Map<String, Object> body = body(job);
        ArmJson.cast(body.get("properties")).put("extendedInfo", Map.of("tasksList", List.of(), "propertyBag", bag));
        return body;
    }

    private static String jobId(Vault vault, String name) {
        return vault.id() + "/backupJobs/" + name;
    }

    // ── Discovery of machines ────────────────────────────────────────────────

    /** {@code ProtectionContainers_Refresh}: there is nothing to look for, as every list reads the machines. */
    private Response refresh(AzureRequest req, Vault vault) {
        String version = RecoveryServicesArmService.apiVersion(req);
        String query = "?api-version=" + (version == null ? "2024-10-01" : version);
        String fabric = RequestUrls.resolveBaseUrl(req, config) + vault.id() + "/backupFabrics/Azure";
        // The time makes the operation readable without a record of it.
        String operation = new UUID(Instant.now().toEpochMilli(), ThreadLocalRandom.current().nextLong()).toString();
        return Response.status(202).header("Azure-AsyncOperation", fabric + "/operationsStatus/" + operation + query)
                .header("Location", fabric + "/operationResults/" + operation + query)
                .header("Retry-After", RecoveryServicesArmService.RETRY_AFTER_SECONDS).build();
    }

    private static Optional<Response> refreshOperation(String method, Vault vault, List<String> tail) {
        String kind = tail.get(4).toLowerCase(Locale.ROOT);
        if (!List.of("operationresults", "operationsstatus").contains(kind)) {
            return Optional.empty();
        }
        return Optional.of(read(method, () -> {
            UUID operation;
            try {
                operation = UUID.fromString(tail.get(5));
            } catch (IllegalArgumentException e) {
                return RecoveryServicesErrors.internalError();
            }
            if ("operationresults".equals(kind)) {
                return Response.noContent().build();
            }
            String time = TIME.format(Instant.ofEpochMilli(operation.getMostSignificantBits()));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("id", operationId(vault, tail));
            body.put("name", tail.get(5));
            body.put("status", "Succeeded");
            body.put("startTime", time);
            body.put("endTime", time);
            return RecoveryServicesArmService.ok(body);
        }));
    }

    /** The machines near the vault that no vault protects. One whose item was deleted is among them again. */
    private Response listProtectable(AzureRequest req, Vault vault) {
        return listed(req, filter -> {
            ArmScope subscription = new ArmScope(ArmResourceId.parse(vault.id()).orElseThrow().subscriptionId(), null);
            return machines.machines(subscription).stream()
                    .filter(vm -> RecoveryServicesArmService.sameLocation(req, vault.location(), vm.getLocation()))
                    .filter(vm -> items.all().stream().map(ArmResourceStore.Stored::value)
                            .noneMatch(item -> item.deletedAt() == null && item.vmId().equalsIgnoreCase(vm.armId())))
                    .map(vm -> protectable(vault, vm)).toList();
        });
    }

    private static Map<String, Object> protectable(Vault vault, VirtualMachine vm) {
        Names names = Names.of(vm.armId());
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("virtualMachineId", vm.armId());
        properties.put("virtualMachineVersion", "Compute");
        properties.put("resourceGroup", names.resourceGroup());
        properties.put("backupManagementType", BackupPolicyRules.VM);
        properties.put("protectableItemType", VM_TYPE);
        properties.put(FRIENDLY_NAME, names.machine());
        properties.put("protectionState", "NotProtected");
        // Azure writes these names in lower case, and those of a protected machine as the machine has them.
        Names lower = new Names(names.resourceGroup().toLowerCase(Locale.ROOT),
                names.machine().toLowerCase(Locale.ROOT));
        return RecoveryServicesModels.childBody(lower.containerId(vault) + "/protectableItems/vm;" + lower.suffix(),
                lower.suffix(), RecoveryServicesModels.CONTAINERS + "/protectableItems", properties);
    }

    // ── Containers ───────────────────────────────────────────────────────────

    /** {@code ProtectionContainers_Get} is not for a virtual machine: Azure refuses it once it has a container. */
    private Response container(Vault vault, String name) {
        return items(vault).stream()
                .anyMatch(item -> name.equalsIgnoreCase("IaasVMContainer;" + Names.of(item.vmId()).suffix()))
                ? RecoveryServicesErrors.notSupportedByProvider()
                : Response.status(404).entity(Map.of()).type("application/json").build();
    }

    private Response listContainers(AzureRequest req, Vault vault) {
        return listed(req, filter -> items(vault).stream().map(item -> container(vault, item))
                .filter(body -> matches(body, filter, FRIENDLY_NAME, FRIENDLY_NAME))
                .filter(body -> matches(body, filter, "status", "registrationStatus")).toList());
    }

    private static Map<String, Object> container(Vault vault, ProtectedItem item) {
        Names names = Names.of(item.vmId());
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("virtualMachineId", item.vmId());
        properties.put("virtualMachineVersion", "Compute");
        properties.put("resourceGroup", names.resourceGroup());
        properties.put(FRIENDLY_NAME, names.machine());
        properties.put("backupManagementType", BackupPolicyRules.VM);
        properties.put("registrationStatus", item.deletedAt() == null ? "Registered" : "SoftDeleted");
        properties.put("healthStatus", "Healthy");
        properties.put("containerType", VM_TYPE);
        properties.put("protectableObjectType", VM_TYPE);
        return RecoveryServicesModels.childBody(names.containerId(vault), "IaasVMContainer;" + names.suffix(),
                RecoveryServicesModels.CONTAINERS, properties);
    }

    private static boolean matches(Map<String, Object> body, Map<String, String> filter, String key, String property) {
        return !filter.containsKey(key)
                || filter.get(key).equalsIgnoreCase(String.valueOf(VaultProperties.at(body, "properties", property)));
    }

    /** A list that has to name a management type; any but that of a virtual machine is empty. */
    private static Response listed(AzureRequest req,
                                   Function<Map<String, String>, List<Map<String, Object>>> answer) {
        Map<String, String> filter = filter(req);
        String type = filter.get(BackupPolicyRules.MANAGEMENT_TYPE);
        if (type == null || !BackupPolicyRules.MANAGEMENT_TYPES.contains(type)) {
            return RecoveryServicesErrors.invalidInput();
        }
        return RecoveryServicesArmService.list(BackupPolicyRules.VM.equals(type) ? answer.apply(filter) : List.of());
    }

    private static Map<String, String> filter(AzureRequest req) {
        String filter = req.queryParams() == null ? null : req.queryParams().get("$filter");
        Map<String, String> parts = new LinkedHashMap<>();
        Matcher matcher = FILTER.matcher(filter == null ? "" : filter);
        while (matcher.find()) {
            parts.put(matcher.group(1), matcher.group(2));
        }
        return parts;
    }

    // ── Items ────────────────────────────────────────────────────────────────

    /** The items of the vault, deleted ones too. A filter on {@code isDeferredDeleted} is one Azure refuses. */
    private Response listItems(AzureRequest req, Vault vault) {
        Map<String, String> filter = filter(req);
        String type = filter.get(BackupPolicyRules.MANAGEMENT_TYPE);
        if (type != null && !BackupPolicyRules.MANAGEMENT_TYPES.contains(type)
                || filter.containsKey("isDeferredDeleted")) {
            return RecoveryServicesErrors.invalidInput();
        }
        if (type != null && !BackupPolicyRules.VM.equals(type)
                || filter.containsKey(ITEM_TYPE) && !"VM".equalsIgnoreCase(filter.get(ITEM_TYPE))) {
            return RecoveryServicesArmService.list(List.of());
        }
        return RecoveryServicesArmService.list(items(vault).stream().map(item -> body(vault, item))
                .filter(body -> matches(body, filter, "policyName", "policyName"))
                .filter(body -> matches(body, filter, FRIENDLY_NAME, FRIENDLY_NAME)).toList());
    }

    private static Map<String, Object> body(Vault vault, ProtectedItem item) {
        Names names = Names.of(item.vmId());
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put(FRIENDLY_NAME, names.machine());
        properties.put("virtualMachineId", item.vmId());
        properties.put("protectionStatus", "Healthy");
        properties.put("protectionState", item.state());
        properties.put("healthStatus", "Passed");
        properties.put("lastBackupStatus", "");
        properties.put("lastBackupTime", "2001-01-01T00:00:00Z");
        properties.put("protectedItemDataId", item.dataId());
        if (item.extendedProperties() != null) {
            properties.put("extendedProperties", item.extendedProperties());
        }
        properties.put("policyType", item.policyType());
        properties.put("protectedItemType", VM_TYPE);
        properties.put("backupManagementType", BackupPolicyRules.VM);
        properties.put("workloadType", "VM");
        properties.put("containerName", names.suffix());
        properties.put("sourceResourceId", item.vmId());
        properties.put("policyId", item.policyName() == null ? ""
                : vault.id() + "/backupPolicies/" + item.policyName());
        properties.put("policyName", item.policyName() == null ? "" : item.policyName());
        properties.put("vaultId", "https://management.azure.com" + vault.id());
        if (item.deletedAt() != null) {
            properties.put("deferredDeleteTimeInUTC", time(item.deletedAt()));
            properties.put("isScheduledForDeferredDelete", true);
            properties.put("deferredDeleteTimeRemaining", span(Duration.between(Instant.now(), purgeTime(item))));
        }
        properties.put("isArchiveEnabled", false);
        properties.put("softDeleteRetentionPeriod", item.retentionDays());
        return RecoveryServicesModels.childBody(item.id(), "VM;" + names.suffix(),
                RecoveryServicesModels.PROTECTED_ITEMS, properties);
    }

    private Optional<ProtectedItem> item(String id) {
        return items.get(ArmResourceId.parse(id).orElseThrow()).map(ArmResourceStore.Stored::value)
                .filter(item -> !expired(item, Instant.now()));
    }

    private List<ProtectedItem> items(Vault vault) {
        return under(ArmResourceId.parse(vault.id()).orElseThrow());
    }

    private List<ProtectedItem> under(ArmResourceId vaultId) {
        return items.under(vaultId).stream().map(ArmResourceStore.Stored::value)
                .filter(item -> !expired(item, Instant.now())).toList();
    }

    /** A deleted item does not keep its machine from another vault. */
    private boolean registeredElsewhere(Vault vault, String vmId) {
        List<ProtectedItem> here = items(vault);
        return items.all().stream().map(ArmResourceStore.Stored::value)
                .anyMatch(item -> item.deletedAt() == null && item.vmId().equalsIgnoreCase(vmId)
                        && !here.contains(item));
    }

    /** The names of the machines the vault protects, or keeps the backups of, without the deleted ones. */
    List<String> protectedMachines(ArmResourceId vaultId) {
        return under(vaultId).stream().filter(item -> item.deletedAt() == null)
                .map(item -> Names.of(item.vmId()).machine()).toList();
    }

    int protectedBy(Vault vault, String policy) {
        return (int) items(vault).stream().filter(item -> policy.equalsIgnoreCase(item.policyName())).count();
    }

    void deleteUnder(ArmResourceId vaultId) {
        items.under(vaultId).forEach(item -> items.delete(item.id()));
        jobs.under(vaultId).forEach(job -> jobs.delete(job.id()));
    }

    void clear() {
        items.clear();
        jobs.clear();
    }

    // ── Values ───────────────────────────────────────────────────────────────

    private static Instant purgeTime(ProtectedItem item) {
        return Instant.parse(item.deletedAt()).plus(Duration.ofDays(item.retentionDays()));
    }

    /** Whether the days a deleted item is kept for are over, so that it is gone. */
    static boolean expired(ProtectedItem item, Instant now) {
        return item.deletedAt() != null && !now.isBefore(purgeTime(item));
    }

    private static String time(String iso) {
        return TIME.format(Instant.parse(iso));
    }

    /** A .NET time span, such as {@code 13.23:59:48.0155755}. */
    private static String span(Duration left) {
        return String.format(Locale.ROOT, "%d.%02d:%02d:%02d.%07d", left.toDays(), left.toHoursPart(),
                left.toMinutesPart(), left.toSecondsPart(), left.toNanosPart() / 100);
    }

    private static String text(Map<String, Object> from, String name) {
        return from.get(name) instanceof String text ? text : "";
    }

    private static String lastSegment(String id) {
        return id.substring(id.lastIndexOf('/') + 1);
    }
}
