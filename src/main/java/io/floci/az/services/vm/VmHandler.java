package io.floci.az.services.vm;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.AzureServiceHandler;
import io.floci.az.core.RequestUrls;
import io.floci.az.core.ServiceRoutes;
import io.floci.az.core.arm.ArmErrors;
import io.floci.az.core.arm.ArmPaths;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.ArmResourceStore;
import io.floci.az.core.arm.ArmResources;
import io.floci.az.core.arm.ArmScope;
import io.floci.az.core.arm.StoreIndexSource;
import io.floci.az.core.cloud.CloudDefaults;
import io.floci.az.services.vm.VmModels.PowerState;
import io.floci.az.services.vm.VmModels.VirtualMachine;
import io.floci.core.json.CoreJackson;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageFactory;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * HTTP handler for Azure Virtual Machines (Microsoft.Compute/virtualMachines) management-plane
 * requests.
 *
 * <h2>Routing</h2>
 * <pre>
 *   GET    subscriptions/{sub}/providers/Microsoft.Compute/virtualMachines                       (list all)
 *   GET    subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Compute/virtualMachines    (list in rg)
 *   PUT    .../virtualMachines/{vm}            create/update
 *   GET    .../virtualMachines/{vm}            (?$expand=instanceView)
 *   PATCH  .../virtualMachines/{vm}            update tags
 *   DELETE .../virtualMachines/{vm}
 *   GET    .../virtualMachines/{vm}/instanceView
 *   GET    .../virtualMachines/{vm}/extensions                                               (list, {@link VmExtensions})
 *   PUT    .../virtualMachines/{vm}/extensions/{ext}      create/update; also GET, PATCH, DELETE
 *   POST   .../virtualMachines/{vm}/{start|powerOff|deallocate|restart|redeploy|reapply}
 *   GET    subscriptions/{sub}[/resourceGroups/{rg}]/providers/Microsoft.Compute/disks              (list, {@link VmDisks})
 *   PUT    .../disks/{disk}                    create/update; also GET, PATCH, DELETE
 *   GET    subscriptions/{sub}[/resourceGroups/{rg}]/providers/Microsoft.Compute/diskEncryptionSets (list, {@link VmDiskEncryptionSets})
 *   PUT    .../diskEncryptionSets/{set}        create/update; also GET, PATCH, DELETE
 *   GET    .../diskEncryptionSets/{set}/associatedResources                                      (the disks that name it)
 *   GET    subscriptions/{sub}[/resourceGroups/{rg}]/providers/Microsoft.SqlVirtualMachine/sqlVirtualMachines (list, {@link VmSqlVirtualMachines})
 *   PUT    .../sqlVirtualMachines/{vm}         create/update; also GET, PATCH, DELETE
 *   GET    subscriptions/{sub}/providers/Microsoft.Compute/locations/{loc}/operations/{opId}   (LRO status; &amp;monitor=true for the Location form)
 *   GET    subscriptions/{sub}/providers/Microsoft.Compute/locations/{loc}/publishers[/...]      (extension images, {@link VmExtensionImages})
 *   GET    subscriptions/{sub}/providers/Microsoft.Compute/skus                                  (Resource SKUs: always empty)
 * </pre>
 *
 * <h2>Mocked mode</h2>
 * <p>When {@code floci-az.services.vm.mocked=true} (default), no Docker container is started.
 * VMs transition immediately to {@code provisioningState=Succeeded} / {@code PowerState/running}.
 * Power actions are pure state transitions. This keeps the service usable in CI without Docker.</p>
 */
@ApplicationScoped
public class VmHandler implements AzureServiceHandler, Resettable, StoreIndexSource {

    private static final Logger LOG = Logger.getLogger(VmHandler.class);

    private static final ObjectMapper MAPPER = CoreJackson.isoDateMapper();

    private static final String NAMESPACE = "Microsoft.Compute";
    private static final String API_VERSION = "2024-11-01";
    private static final String TYPE = "Microsoft.Compute/virtualMachines";
    private static final String FAILED = "Failed";
    private static final int LOCK_STRIPES = 64;
    private static final String MONITOR = "&monitor=true";
    private static final String RETRY_AFTER_SECONDS = "1";
    private static final String OPERATION_ERROR_CODE = "InternalServerError";
    /** A VM's extensions collection, or one extension: the VM's name, then the extension's when there is one. */
    private static final Pattern EXTENSIONS = Pattern.compile(
            "(?i:virtualMachines)/([^/?]+)/(?i:extensions)(?:/([^/?]+))?/?(?:[?].*)?");
    /** The disks collection, or one disk: its name when there is one. */
    private static final Pattern DISKS = Pattern.compile("(?i:disks)(?:/([^/?]+))?/?(?:[?].*)?");
    /** The disk encryption sets collection, or one set: its name, then whether it is its associatedResources. */
    private static final Pattern DISK_ENCRYPTION_SETS = Pattern.compile(
            "(?i:diskEncryptionSets)(?:/([^/?]+)(/(?i:associatedResources))?)?/?(?:[?].*)?");
    /** The SQL virtual machines collection, or one: its name when there is one. */
    private static final Pattern SQL_VIRTUAL_MACHINES = Pattern.compile(
            "(?i:sqlVirtualMachines)(?:/([^/?]+))?/?(?:[?].*)?");
    private static final String ATTACH = "Attach";
    /**
     * The subscription's Resource SKUs ({@code ResourceSkus_List}). Azure's list is thousands of entries that differ by
     * region and subscription, with no public source, so none is listed: the answer Azure gives a location that offers
     * no SKUs. A filter on the location or any other field therefore answers the same empty list.
     */
    private static final String SKUS = "(?i:skus)/?(?:[?].*)?";

    private final VmOperations operations = new VmOperations();
    private final VmExtensions extensions;
    private final VmDisks disks;
    private final VmDiskEncryptionSets encryptionSets;
    private final VmSqlVirtualMachines sqlVms;

    private final EmulatorConfig config;
    private final VmContainerManager containerManager;
    /**
     * Every VM, keyed by its canonical id. Before the store, VMs were kept under raw-case {@code sub/rg/name}; those
     * entries are read as they are and move to their canonical key on their next write.
     */
    private final ArmResourceStore<VirtualMachine> store;
    // A create, a retry or a power action reads the VM record, may replace the backing container, and
    // writes the record back. Two of those overlapping on one VM would let the slower one save the id
    // of a container the other already removed. A VM always maps to the same lock, whatever casing the
    // request used, because the lock follows the canonical id; the set is fixed
    // in size so it does not grow with the VM names ever seen.
    private final Object[] vmLocks = Stream.generate(Object::new).limit(LOCK_STRIPES).toArray();
    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "vm-readiness-poller");
        t.setDaemon(true);
        return t;
    });

    private final CloudDefaults defaults;

    @Inject
    public VmHandler(EmulatorConfig config,
                     VmContainerManager containerManager,
                     StorageFactory storageFactory,
                     CloudDefaults defaults,
                     VmDisks disks,
                     VmDiskEncryptionSets encryptionSets,
                     VmSqlVirtualMachines sqlVms) {
        this.defaults = defaults;
        this.config = config;
        this.containerManager = containerManager;
        this.store = ArmResourceStore.create(storageFactory, "vm", VirtualMachine.class, VirtualMachine::armId,
                key -> true);
        this.extensions = new VmExtensions(storageFactory);
        this.disks = disks;
        this.encryptionSets = encryptionSets;
        this.sqlVms = sqlVms;
    }

    @PostConstruct
    public void init() {
        dropShadowedVms();
        if (!config.services().vm().mocked()) {
            startReadinessPoller();
        }
    }

    /**
     * Old raw-case keys could hold one VM under several casings, each with a backing container of its own (named
     * from the record's {@code vmId}). The store serves one of them; the others are removed here, with their
     * containers, before anything could drop them and leave the containers running.
     */
    void dropShadowedVms() {
        for (ArmResourceStore.Stored<VirtualMachine> shadowed : store.removeShadowedLegacy()) {
            VirtualMachine vm = shadowed.value();
            LOG.infov("VM {0}: dropping the duplicate stored under {1}/{2}", vm.getName(), vm.getSubscriptionId(),
                    vm.getResourceGroup());
            if (!config.services().vm().mocked()) {
                try {
                    containerManager.removeVm(vm);
                } catch (Exception e) {
                    LOG.warnv("Error removing the container of duplicate VM {0}: {1}", vm.getName(), e.getMessage());
                }
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        poller.shutdownNow();
        if (!config.services().vm().mocked()) {
            scanAll().forEach(vm -> {
                try {
                    containerManager.removeVm(vm);
                } catch (Exception e) {
                    LOG.warnv("Error removing container for VM {0}: {1}", vm.getName(), e.getMessage());
                }
            });
        }
    }

    @Override
    public String getServiceType() { return "vm"; }

    @Override
    public boolean enabled(String serviceType) {
        return config.services().vm().enabled();
    }

    @Override
    public ServiceRoutes routes() {
        return ServiceRoutes.builder()
                .provider("Microsoft.Compute")
                .provider(VmSqlVirtualMachines.NAMESPACE)
                .build();
    }

    @Override
    public Response handle(AzureRequest req) {
        String fullPath = req.resourcePath();
        String method = req.method().toUpperCase();
        if (ArmPaths.containsIgnoreCase(fullPath, "/providers/" + VmSqlVirtualMachines.NAMESPACE + "/")) {
            return handleSqlVirtualMachines(req, fullPath, method);
        }
        String tail = extractComputePath(fullPath);

        LOG.debugf("VmHandler: %s %s (tail=%s)", method, fullPath, tail);

        // ── LRO operation status: the outcome the power action recorded ─────────
        if (tail.matches("locations/[^/]+/operation(?:s|Results)/[^/?]+.*")) {
            return operationStatus(req, segment(tail, 3));
        }

        // ── Extension images ────────────────────────────────────────────────────
        Matcher images = VmExtensionImages.PATH.matcher(tail);
        if (images.matches() && !ArmPaths.containsIgnoreCase(fullPath, "/resourceGroups/")) {
            return VmExtensionImages.handle(req, method, extractSubscriptionId(fullPath), images.group(1),
                    images.group(2));
        }

        // ── Managed disks ───────────────────────────────────────────────────────
        Matcher disk = DISKS.matcher(tail);
        if (disk.matches()) {
            ArmScope scope = new ArmScope(extractSubscriptionId(fullPath),
                    ArmPaths.containsIgnoreCase(fullPath, "/resourceGroups/") ? extractResourceGroup(fullPath) : null);
            if (scope.resourceGroup() == null && disk.group(1) != null) {
                return armNotFound("Unsupported Microsoft.Compute path: " + tail);
            }
            return disks.handle(req, method, scope, disk.group(1), this::holders);
        }

        // ── Disk encryption sets ────────────────────────────────────────────────
        Matcher set = DISK_ENCRYPTION_SETS.matcher(tail);
        if (set.matches()) {
            ArmScope scope = new ArmScope(extractSubscriptionId(fullPath),
                    ArmPaths.containsIgnoreCase(fullPath, "/resourceGroups/") ? extractResourceGroup(fullPath) : null);
            if (scope.resourceGroup() == null && set.group(1) != null) {
                return armNotFound("Unsupported Microsoft.Compute path: " + tail);
            }
            return encryptionSets.handle(req, method, scope, set.group(1), set.group(2) != null,
                    disks::encryptedWith, disks::exclusively);
        }

        // ── Resource SKUs: listed empty, as Azure lists a location that offers none ──
        if (tail.matches(SKUS) && "GET".equals(method)
                && !ArmPaths.containsIgnoreCase(fullPath, "/resourceGroups/")) {
            return Response.ok(Map.of("value", List.of())).type("application/json").build();
        }

        // ── List in subscription ───────────────────────────────────────────────
        if (tail.matches("(?i:virtualMachines)(?:[?].*)?")
                && !ArmPaths.containsIgnoreCase(fullPath, "/resourceGroups/")) {
            return handleListSubscription(extractSubscriptionId(fullPath), expandsInstanceView(req));
        }

        // ── List in resource group ──────────────────────────────────────────────
        if (tail.matches("(?i:virtualMachines)(?:[?].*)?") && "GET".equals(method)) {
            return handleListByResourceGroup(extractSubscriptionId(fullPath),
                    extractResourceGroup(fullPath), expandsInstanceView(req));
        }

        String sub = extractSubscriptionId(fullPath);
        String rg = extractResourceGroup(fullPath);

        // ── Extensions, under their VM's lock ───────────────────────────────────
        Matcher extension = EXTENSIONS.matcher(tail);
        if (extension.matches()) {
            ArmResourceId id = vmId(sub, rg, extension.group(1));
            synchronized (lockFor(id)) {
                return extensions.handle(req, method, id, getVm(id).orElse(null), extension.group(2));
            }
        }

        // ── instanceView ──────────────────────────────────────────────────────
        if (tail.matches("(?i:virtualMachines)/[^/]+/instanceView(?:[?].*)?") && "GET".equals(method)) {
            return handleInstanceView(sub, rg, segment(tail, 1));
        }

        // ── Power actions ───────────────────────────────────────────────────────
        if (tail.matches("(?i:virtualMachines)/[^/]+/(start|powerOff|deallocate|restart|redeploy|reapply)(?:[?].*)?")
                && "POST".equals(method)) {
            return handlePowerAction(sub, rg, segment(tail, 1), segment(tail, 2), req);
        }

        // ── Single VM CRUD ────────────────────────────────────────────────────────
        if (tail.matches("(?i:virtualMachines)/[^/]+(?:[?].*)?")) {
            String vmName = segment(tail, 1);
            return switch (method) {
                case "GET"    -> handleGet(sub, rg, vmName, expandsInstanceView(req));
                case "PUT"    -> handleCreateOrUpdate(sub, rg, vmName, req);
                case "PATCH"  -> handleUpdateTags(sub, rg, vmName, req);
                case "DELETE" -> handleDelete(sub, rg, vmName);
                default       -> methodNotAllowed();
            };
        }

        return armNotFound("Unsupported Microsoft.Compute path: " + tail);
    }

    private Response handleSqlVirtualMachines(AzureRequest req, String fullPath, String method) {
        String tail = ArmPaths.afterProvider(fullPath, VmSqlVirtualMachines.NAMESPACE, fullPath);
        Matcher sqlVm = SQL_VIRTUAL_MACHINES.matcher(tail);
        ArmScope scope = new ArmScope(extractSubscriptionId(fullPath),
                ArmPaths.containsIgnoreCase(fullPath, "/resourceGroups/") ? extractResourceGroup(fullPath) : null);
        if (!sqlVm.matches() || scope.resourceGroup() == null && sqlVm.group(1) != null) {
            return armNotFound("Unsupported " + VmSqlVirtualMachines.NAMESPACE + " path: " + tail);
        }
        return sqlVms.handle(req, method, scope, sqlVm.group(1), (id, action) -> {
            synchronized (lockFor(id)) {
                return action.apply(getVm(id));
            }
        });
    }

    // ── CRUD ───────────────────────────────────────────────────────────────────

    private Response handleCreateOrUpdate(String sub, String rg, String vmName, AzureRequest req) {
        try {
            JsonNode body = readBody(req.bodyStream());
            String location = body.path("location").asString(defaults.defaultLocation(req.scope()));
            Map<String, String> tags = parseTags(body.path("tags"));
            Map<String, Object> properties = objectToMap(body.path("properties"));
            dropEmptyAdditionalCapabilities(properties);

            ArmResourceId id = vmId(sub, rg, vmName);
            synchronized (lockFor(id)) {
                return createOrUpdate(id, sub, rg, vmName, location, tags, properties);
            }
        } catch (Exception e) {
            LOG.errorf(e, "Error creating/updating VM %s", vmName);
            return badRequest("Invalid request: " + e.getMessage());
        }
    }

    /**
     * Writes the VM under its lock. The check of the disks it attaches and the write that records them run with no
     * disk write or delete in progress, so a disk cannot be deleted, or attached elsewhere, between the two. A
     * container the VM needs is started after that, so a slow start holds up no other VM's or disk's write.
     */
    private Response createOrUpdate(ArmResourceId id, String sub, String rg, String vmName, String location,
                                    Map<String, String> tags, Map<String, Object> properties) {
        VmWrite write = disks.exclusively(() -> record(id, sub, rg, vmName, location, tags, properties));
        if (write.refused() != null) {
            return write.refused();
        }
        VirtualMachine vm = write.vm();
        if (write.provision()) {
            // Real mode: launch a backing container; the readiness poller flips the VM to
            // Succeeded once it is running. A PUT on a Failed VM retries provisioning.
            startContainer(vm);
            store.put(vm);
        }
        return Response.status(write.created() ? 201 : 200)
                .entity(toArmResponse(vm, false))
                .type("application/json")
                .build();
    }

    /** The outcome of {@link #record}: the VM as stored, or the error that refused the write. */
    private record VmWrite(VirtualMachine vm, boolean created, boolean provision, Response refused) {
        static VmWrite refusedWith(Response error) {
            return new VmWrite(null, false, false, error);
        }
    }

    /** Checks the disks the VM attaches and stores it; a VM whose container is to start is stored {@code Creating}. */
    private VmWrite record(ArmResourceId id, String sub, String rg, String vmName, String location,
                           Map<String, String> tags, Map<String, Object> properties) {
        Response refused = refusedDataDisk(id, location, properties);
        if (refused != null) {
            return VmWrite.refusedWith(refused);
        }
        Optional<VirtualMachine> existing = getVm(id);
        boolean isNew = existing.isEmpty();

        VirtualMachine vm = existing.orElseGet(VirtualMachine::new);
        if (isNew) {
            vm.setSubscriptionId(sub);
            vm.setResourceGroup(rg);
            vm.setName(vmName);
            vm.setVmId(UUID.randomUUID().toString());
            vm.setTimeCreated(Instant.now());
        }
        vm.setLocation(location);
        vm.setTags(tags.isEmpty() ? null : tags);
        vm.setProperties(properties);

        boolean provision = false;
        if (config.services().vm().mocked()) {
            // Mocked mode: VM is provisioned and powered on immediately (no Docker).
            vm.setProvisioningState("Succeeded");
            if (isNew || vm.getPowerState() == null) {
                vm.setPowerState(PowerState.RUNNING.code());
            }
        } else if (isNew || FAILED.equals(vm.getProvisioningState())) {
            vm.setProvisioningState("Creating");
            vm.setPowerState(PowerState.STARTING.code());
            provision = true;
        } else {
            // Real mode update: keep the existing container and power state.
            vm.setProvisioningState("Succeeded");
        }

        store.put(vm);
        return new VmWrite(vm, isNew, provision, null);
    }

    /**
     * The refusal Azure answers a VM write with for a data disk it attaches ({@code createOption} {@code Attach}),
     * or null when every one can be attached. Each was seen on Azure:
     * <ul>
     *   <li>a {@code managedDisk.id} that is not a resource id: 400 {@code LinkedInvalidPropertyId};</li>
     *   <li>one that names a resource that is not a disk: 400 {@code InvalidParameter}, with the disk the entry's name
     *       would name as its target;</li>
     *   <li>one in another subscription: 403 {@code LinkedAuthorizationFailed} when that subscription is not known,
     *       and the read-only refusal when it does not allow writes, since an attach is a write on the disk;</li>
     *   <li>a disk that does not exist, or is in another region: 404 {@code NotFound};</li>
     *   <li>no {@code managedDisk.id}: 404 {@code NotFound} naming the disk the entry's name names in the VM's
     *       resource group when there is none, and 400 {@code InvalidParameter} when there is;</li>
     *   <li>a disk another VM has attached: 409 {@code ConflictingUserInput}, unless its {@code maxShares} lets more
     *       than one VM share it.</li>
     * </ul>
     */
    private Response refusedDataDisk(ArmResourceId vmId, String location, Map<String, Object> properties) {
        List<Map<?, ?>> dataDisks = dataDisks(properties);
        Map<String, String> holders = null;
        for (int index = 0; index < dataDisks.size(); index++) {
            Map<?, ?> dataDisk = dataDisks.get(index);
            if (!ATTACH.equalsIgnoreCase(String.valueOf(dataDisk.get("createOption")))) {
                continue;
            }
            String entryName = dataDisk.get("name") instanceof String named ? named : null;
            Optional<String> sentId = managedDiskId(dataDisk);
            ArmResourceId diskId;
            if (sentId.isPresent()) {
                Optional<ArmResourceId> parsed = sentId.flatMap(ArmResourceId::parse);
                if (parsed.isEmpty() || parsed.get().subscriptionId() == null) {
                    return ArmErrors.error(400, "LinkedInvalidPropertyId", "Property id '" + sentId.get()
                            + "' at path 'properties.storageProfile.dataDisks[" + index + "].managedDisk.id' is "
                            + "invalid. Expect fully qualified resource Id that start with "
                            + "'/subscriptions/{subscriptionId}' or '/providers/{resourceProviderNamespace}/'.");
                }
                if (!VmDisks.TYPE.equalsIgnoreCase(parsed.get().typePath()) || parsed.get().name() == null) {
                    return VmDisks.notADisk(entryName == null ? null
                            : VmDisks.diskId(vmId.subscriptionId(), vmId.resourceGroup(), entryName).id());
                }
                diskId = parsed.get();
                Response linked = disks.linkRefused(vmId, diskId);
                if (linked != null) {
                    return linked;
                }
            } else if (entryName != null) {
                diskId = VmDisks.diskId(vmId.subscriptionId(), vmId.resourceGroup(), entryName);
            } else {
                continue;
            }
            Optional<String> diskLocation = disks.location(diskId);
            if (diskLocation.isEmpty() || !sameLocation(diskLocation.get(), location)) {
                return sentId.isPresent() ? VmDisks.attachTargetNotFound(sentId.get(), diskId)
                        : VmDisks.attachByNameNotFound(diskId);
            }
            if (sentId.isEmpty()) {
                return VmDisks.managedDiskMissing();
            }
            if (holders == null) {
                holders = holders();
            }
            String holder = holders.get(diskId.canonicalKey());
            if (holder != null && !holder.equalsIgnoreCase(vmId.id()) && !disks.shareable(diskId)) {
                return VmDisks.attachedElsewhere(diskId, holder);
            }
        }
        return null;
    }

    /** Whether two locations are the same region, as Azure compares them: without case or spaces. */
    private static boolean sameLocation(String one, String other) {
        return other != null && squash(one).equals(squash(other));
    }

    private static String squash(String location) {
        return location.replace(" ", "").toLowerCase(Locale.ROOT);
    }

    /**
     * The id of the VM each managed disk is attached to, as its OS disk or a data disk, keyed by the disk id's
     * {@link ArmResourceId#canonicalKey()}: one pass over the VMs, however many disks a request answers.
     */
    Map<String, String> holders() {
        Map<String, String> holders = new HashMap<>();
        for (VirtualMachine vm : scanAll()) {
            for (ArmResourceId disk : referencedDisks(vm.getProperties())) {
                holders.putIfAbsent(disk.canonicalKey(), vm.armId());
            }
        }
        return holders;
    }

    /** Every managed disk a VM's storage profile points at: its OS disk and its data disks. */
    private static List<ArmResourceId> referencedDisks(Map<String, Object> properties) {
        List<Map<?, ?>> referencing = new ArrayList<>(dataDisks(properties));
        if (storageProfile(properties).get("osDisk") instanceof Map<?, ?> osDisk) {
            referencing.add(osDisk);
        }
        return referencing.stream()
                .map(VmHandler::managedDiskId)
                .flatMap(Optional::stream)
                .map(ArmResourceId::parse)
                .flatMap(Optional::stream)
                .toList();
    }

    private static Map<?, ?> storageProfile(Map<String, Object> properties) {
        return properties != null && properties.get("storageProfile") instanceof Map<?, ?> profile
                ? profile : Map.of();
    }

    private static List<Map<?, ?>> dataDisks(Map<String, Object> properties) {
        if (!(storageProfile(properties).get("dataDisks") instanceof List<?> list)) {
            return List.of();
        }
        List<Map<?, ?>> dataDisks = new ArrayList<>();
        for (Object entry : list) {
            if (entry instanceof Map<?, ?> dataDisk) {
                dataDisks.add(dataDisk);
            }
        }
        return dataDisks;
    }

    private static Optional<String> managedDiskId(Map<?, ?> disk) {
        return disk.get("managedDisk") instanceof Map<?, ?> managed && managed.get("id") instanceof String id
                ? Optional.of(id) : Optional.empty();
    }

    /**
     * Starts the backing container. A start failure leaves the VM {@code Failed} with no power
     * state, as the other container-backed services do, so pollers on the create stop with an
     * error instead of reporting a VM that does not exist as running.
     */
    private void provisionContainer(VirtualMachine vm) {
        vm.setProvisioningState("Creating");
        vm.setPowerState(PowerState.STARTING.code());
        startContainer(vm);
    }

    /** Starts the container of a VM that is {@code Creating}; a failure leaves it as {@link #provisionContainer} says. */
    private void startContainer(VirtualMachine vm) {
        try {
            containerManager.startVm(vm);
        } catch (Exception e) {
            LOG.errorf(e, "Failed to start container for VM %s", vm.getName());
            vm.setProvisioningState(FAILED);
            vm.setPowerState(null);
            vm.setContainerId(null);
        }
    }

    private Response handleGet(String sub, String rg, String vmName, boolean expandInstanceView) {
        return getVm(vmId(sub, rg, vmName))
                .map(vm -> Response.ok(toArmResponse(vm, expandInstanceView)).type("application/json").build())
                .orElseGet(() -> armNotFound("The Resource 'Microsoft.Compute/virtualMachines/" + vmName
                        + "' under resource group '" + rg + "' was not found."));
    }

    private Response handleUpdateTags(String sub, String rg, String vmName, AzureRequest req) {
        ArmResourceId id = vmId(sub, rg, vmName);
        Map<String, String> tags;
        try {
            tags = parseTags(readBody(req.bodyStream()).path("tags"));
        } catch (Exception e) {
            return badRequest("Invalid request: " + e.getMessage());
        }
        synchronized (lockFor(id)) {
            Optional<VirtualMachine> found = getVm(id);
            if (found.isEmpty()) {
                return armNotFound("Virtual machine '" + vmName + "' not found.");
            }
            VirtualMachine vm = found.get();
            vm.setTags(tags.isEmpty() ? null : tags);
            store.put(vm);
            return Response.ok(toArmResponse(vm, false)).type("application/json").build();
        }
    }

    private Response handleDelete(String sub, String rg, String vmName) {
        ArmResourceId id = vmId(sub, rg, vmName);
        synchronized (lockFor(id)) {
            if (!config.services().vm().mocked()) {
                getVm(id).ifPresent(vm -> {
                    try {
                        containerManager.removeVm(vm);
                    } catch (Exception e) {
                        LOG.warnv("Error removing container for VM {0}: {1}", vmName, e.getMessage());
                    }
                });
            }
            store.delete(id);
            extensions.deleteAll(id);
            sqlVms.deleteOf(id);
            operations.settle(id, VmOperations.Status.FAILED, vmGoneMessage(id));
        }
        // Delete synchronously with 204 No Content. The azurerm provider's virtualmachines
        // DeleteThenPoll treats a 202/200 as a long-running operation and polls the collection
        // forever against the emulator; a terminal 204 signals the delete is complete so
        // `terraform destroy` proceeds. 204 is also idempotent for an already-absent VM.
        return Response.status(204).build();
    }

    private Response handleListSubscription(String sub, boolean expandInstanceView) {
        return list(new ArmScope(sub, null), expandInstanceView);
    }

    private Response handleListByResourceGroup(String sub, String rg, boolean expandInstanceView) {
        return list(new ArmScope(sub, rg), expandInstanceView);
    }

    private Response list(ArmScope scope, boolean expandInstanceView) {
        List<Map<String, Object>> items = new ArrayList<>();
        store.list(scope).forEach(stored -> items.add(toArmResponse(stored.value(), expandInstanceView)));
        return Response.ok(Map.of("value", items)).type("application/json").build();
    }

    private Response handleInstanceView(String sub, String rg, String vmName) {
        // The instanceView endpoint returns the bare VirtualMachineInstanceView object
        // (no id/name/type wrapper) — see Compute spec VirtualMachine_Get_InstanceView.
        return getVm(vmId(sub, rg, vmName))
                .map(vm -> Response.ok(instanceViewBody(vm)).type("application/json").build())
                .orElseGet(() -> armNotFound("Virtual machine '" + vmName + "' not found."));
    }

    private Response handlePowerAction(String sub, String rg, String vmName, String action, AzureRequest req) {
        ArmResourceId id = vmId(sub, rg, vmName);
        synchronized (lockFor(id)) {
            return applyPowerAction(id, sub, vmName, action, req);
        }
    }

    private Response applyPowerAction(ArmResourceId id, String sub, String vmName, String action, AzureRequest req) {
        Optional<VirtualMachine> found = getVm(id);
        if (found.isEmpty()) {
            return armNotFound("Virtual machine '" + vmName + "' not found.");
        }
        VirtualMachine vm = found.get();
        PowerState target = switch (action) {
            case "powerOff"   -> PowerState.STOPPED;
            case "deallocate" -> PowerState.DEALLOCATED;
            default           -> PowerState.RUNNING;  // start, restart, redeploy, reapply
        };

        if (!config.services().vm().mocked() && lacksContainer(vm)) {
            return handlePowerActionWithoutContainer(id, vm, target, req);
        }

        if (!config.services().vm().mocked()) {
            // Map the Azure power action onto the backing container. A failure leaves the VM as it
            // was and fails the operation, so a client polling it sees the error instead of a
            // power state the container never reached.
            String failure;
            try {
                boolean reached = switch (action) {
                    case "powerOff", "deallocate"        -> containerManager.stopContainer(vm);
                    case "restart", "redeploy", "reapply" -> containerManager.restartContainer(vm);
                    default                               -> containerManager.startContainer(vm);
                };
                failure = reached ? null : "the backing container did not reach the requested state.";
            } catch (Exception e) {
                failure = e.getMessage();
            }
            if (failure != null) {
                LOG.warnv("Power action {0} on VM {1} failed: {2}", action, vmName, failure);
                String message = "The " + action + " operation on virtual machine '" + vmName + "' failed: "
                        + failure;
                return acceptedWithAsync(sub, vm.getLocation(),
                        operations.issue(id, vm.getVmId(), VmOperations.Status.FAILED, message), req);
            }
        }

        vm.setPowerState(target.code());
        vm.setProvisioningState("Succeeded");
        store.put(vm);
        return acceptedWithAsync(sub, vm.getLocation(),
                operations.issue(id, vm.getVmId(), VmOperations.Status.SUCCEEDED, null), req);
    }

    /** A VM whose provisioning failed has no backing container for a power action to act on. */
    private static boolean lacksContainer(VirtualMachine vm) {
        return FAILED.equals(vm.getProvisioningState()) && vm.getContainerId() == null;
    }

    /**
     * Power action on a {@code Failed} VM. Recording the target power state here would report a
     * running VM that has no container and hide the failure from the next PUT. An action that
     * powers the VM on retries provisioning instead, and its operation follows that provisioning;
     * one that powers it off leaves it as it is and succeeds, since there is nothing to stop.
     */
    private Response handlePowerActionWithoutContainer(ArmResourceId id, VirtualMachine vm, PowerState target,
                                                       AzureRequest req) {
        String operationId;
        if (target == PowerState.RUNNING) {
            provisionContainer(vm);
            store.put(vm);
            operationId = FAILED.equals(vm.getProvisioningState())
                    ? operations.issue(id, vm.getVmId(), VmOperations.Status.FAILED, provisioningFailedMessage(vm))
                    : operations.issue(id, vm.getVmId(), VmOperations.Status.IN_PROGRESS, null);
        } else {
            operationId = operations.issue(id, vm.getVmId(), VmOperations.Status.SUCCEEDED, null);
        }
        return acceptedWithAsync(vm.getSubscriptionId(), vm.getLocation(), operationId, req);
    }

    private static String vmGoneMessage(ArmResourceId id) {
        return "The virtual machine '" + id.name() + "' was deleted before the operation completed.";
    }

    private static String provisioningFailedMessage(VirtualMachine vm) {
        return "The backing container for virtual machine '" + vm.getName() + "' could not be started.";
    }

    // ── ARM response builders ────────────────────────────────────────────────────

    private Map<String, Object> toArmResponse(VirtualMachine vm, boolean expandInstanceView) {
        Map<String, Object> props = vm.getProperties() != null
                ? new LinkedHashMap<>(vm.getProperties())
                : new LinkedHashMap<>();
        // A VM stored before PUT dropped the empty object still carries it.
        dropEmptyAdditionalCapabilities(props);
        fillInDataDisks(props);
        props.put("vmId", vm.getVmId());
        props.put("provisioningState", vm.getProvisioningState());
        if (vm.getTimeCreated() != null) {
            props.put("timeCreated", OffsetDateTime.ofInstant(vm.getTimeCreated(), ZoneOffset.UTC).toString());
        }
        if (expandInstanceView) {
            props.put("instanceView", instanceViewBody(vm));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", vm.armId());
        out.put("name", vm.getName());
        out.put("type", TYPE);
        out.put("location", vm.getLocation());
        if (vm.getTags() != null && !vm.getTags().isEmpty()) {
            out.put("tags", vm.getTags());
        }
        out.put("properties", props);
        return out;
    }

    /**
     * Each data disk as Azure answers it: with {@code deleteOption} {@code Detach} and {@code toBeDetached} false
     * when the VM did not set them, and, for a managed disk the emulator has, that disk's {@code diskSizeGB}. The
     * stored VM is not changed: {@code props} holds copies of the storage profile and its disks.
     */
    private void fillInDataDisks(Map<String, Object> props) {
        if (!(props.get("storageProfile") instanceof Map<?, ?> profile)
                || !(profile.get("dataDisks") instanceof List<?>)) {
            return;
        }
        List<Object> filled = new ArrayList<>();
        for (Object entry : (List<?>) profile.get("dataDisks")) {
            if (!(entry instanceof Map<?, ?> sent)) {
                filled.add(entry);
                continue;
            }
            Map<String, Object> dataDisk = new LinkedHashMap<>();
            sent.forEach((key, value) -> dataDisk.put(String.valueOf(key), value));
            dataDisk.putIfAbsent("deleteOption", "Detach");
            dataDisk.putIfAbsent("toBeDetached", false);
            managedDiskId(sent).flatMap(ArmResourceId::parse)
                    .filter(parsed -> VmDisks.TYPE.equalsIgnoreCase(parsed.typePath()) && parsed.name() != null)
                    .flatMap(disks::sizeGb)
                    .ifPresent(size -> dataDisk.put("diskSizeGB", size));
            filled.add(dataDisk);
        }
        Map<String, Object> storageProfile = new LinkedHashMap<>();
        profile.forEach((key, value) -> storageProfile.put(String.valueOf(key), value));
        storageProfile.put("dataDisks", filled);
        props.put("storageProfile", storageProfile);
    }

    private Map<String, Object> instanceViewBody(VirtualMachine vm) {
        String computerName = osProfileComputerName(vm);

        List<Map<String, Object>> statuses = new ArrayList<>();
        if (FAILED.equals(vm.getProvisioningState())) {
            // A VM whose provisioning failed has no power state to report.
            statuses.add(Map.of(
                    "code", "ProvisioningState/failed",
                    "level", "Error",
                    "displayStatus", "Provisioning failed",
                    "message", "The backing container for the virtual machine could not be started."));
        } else {
            PowerState power = PowerState.fromCode(vm.getPowerState());
            statuses.add(Map.of(
                    "code", "ProvisioningState/" + lower(vm.getProvisioningState()),
                    "level", "Info",
                    "displayStatus", "Provisioning succeeded"));
            statuses.add(Map.of(
                    "code", power.statusCode(),
                    "level", "Info",
                    "displayStatus", power.displayStatus()));
        }

        Map<String, Object> view = new LinkedHashMap<>();
        if (computerName != null) {
            view.put("computerName", computerName);
        }
        view.put("osName", "Linux");
        view.put("statuses", statuses);
        return view;
    }

    @SuppressWarnings("unchecked")
    private static String osProfileComputerName(VirtualMachine vm) {
        if (vm.getProperties() == null) { return vm.getName(); }
        Object osProfile = vm.getProperties().get("osProfile");
        if (osProfile instanceof Map<?, ?> m) {
            Object cn = ((Map<String, Object>) m).get("computerName");
            if (cn != null) { return cn.toString(); }
        }
        return vm.getName();
    }

    /**
     * 202 for an issued power action. As on Compute, the two headers are different URLs on one operation:
     * {@code Azure-AsyncOperation} is the operation resource (always 200, outcome in {@code status}), and
     * {@code Location} adds {@code monitor=true} and answers the way the action would have synchronously
     * (202 while it runs). A Location poller reads any 200 as success, so one URL cannot serve both.
     */
    private Response acceptedWithAsync(String sub, String location, String operationId, AzureRequest req) {
        String loc = (location == null || location.isBlank()) ? defaults.defaultLocation() : location;
        String url = operationUrl(req, sub, loc, operationId);
        return Response.status(202)
                .header("Azure-AsyncOperation", url)
                .header("Location", url + MONITOR)
                .header("Retry-After", RETRY_AFTER_SECONDS)
                .build();
    }

    private String operationUrl(AzureRequest req, String sub, String location, String operationId) {
        return RequestUrls.resolveBaseUrl(req, config) + "/subscriptions/" + sub
                + "/providers/Microsoft.Compute/locations/" + location
                + "/operations/" + operationId + "?api-version=" + API_VERSION;
    }

    /**
     * The poll of an issued power action. An id this handler never issued, or one evicted from the bounded
     * record, is 404 rather than a success. The error code of a failed operation is {@code InternalServerError}:
     * no reference settles the code Compute uses when a VM fails to start, and the failure here is the
     * emulator's own container.
     */
    private Response operationStatus(AzureRequest req, String operationId) {
        String sub = extractSubscriptionId(req.resourcePath());
        // An operation belongs to its VM's subscription; under any other it does not exist.
        Optional<VmOperations.VmOperation> found = operations.get(operationId)
                .filter(operation -> sub.equalsIgnoreCase(operation.vmId().subscriptionId()))
                .map(this::resolve);
        if (found.isEmpty()) {
            return ArmErrors.notFound("The operation '" + operationId + "' was not found.");
        }
        VmOperations.VmOperation operation = found.get();
        boolean monitor = req.queryParams() != null && "true".equalsIgnoreCase(req.queryParams().get("monitor"));
        if (monitor) {
            return switch (operation.status()) {
                case IN_PROGRESS -> Response.status(202)
                        .header("Location", operationUrl(req, sub,
                                segment(extractComputePath(req.resourcePath()), 1), operationId) + MONITOR)
                        .header("Retry-After", RETRY_AFTER_SECONDS)
                        .build();
                case SUCCEEDED -> Response.ok().build();
                case FAILED -> ArmErrors.error(500, OPERATION_ERROR_CODE, operation.errorMessage());
            };
        }
        return Response.ok(operationBody(operation)).type("application/json").build();
    }

    /**
     * An operation that follows a VM's provisioning is settled when that provisioning ends: by the readiness
     * poller when the VM comes up, and by a delete. This covers what neither saw (a PUT that settled the VM),
     * from the same VM instance only: a VM deleted and recreated under the name is a different VM.
     */
    private VmOperations.VmOperation resolve(VmOperations.VmOperation operation) {
        if (operation.status().terminal()) {
            return operation;
        }
        synchronized (lockFor(operation.vmId())) {
            Optional<VmOperations.VmOperation> settled = operations.get(operation.id());
            if (settled.isPresent() && settled.get().status().terminal()) {
                return settled.get();
            }
            Optional<VirtualMachine> vm = getVm(operation.vmId())
                    .filter(found -> Objects.equals(found.getVmId(), operation.vmInstanceId()));
            VmOperations.VmOperation resolved;
            if (vm.isEmpty()) {
                resolved = operation.resolved(VmOperations.Status.FAILED, vmGoneMessage(operation.vmId()));
            } else if (FAILED.equals(vm.get().getProvisioningState())) {
                resolved = operation.resolved(VmOperations.Status.FAILED, provisioningFailedMessage(vm.get()));
            } else if ("Creating".equals(vm.get().getProvisioningState())) {
                return operation;
            } else {
                resolved = operation.resolved(VmOperations.Status.SUCCEEDED, null);
            }
            operations.update(resolved);
            return resolved;
        }
    }

    private static Map<String, Object> operationBody(VmOperations.VmOperation operation) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", operation.id());
        body.put("status", operation.status().wireName());
        body.put("startTime", OffsetDateTime.ofInstant(operation.startTime(), ZoneOffset.UTC).toString());
        if (operation.endTime() != null) {
            body.put("endTime", OffsetDateTime.ofInstant(operation.endTime(), ZoneOffset.UTC).toString());
        }
        if (operation.status() == VmOperations.Status.FAILED) {
            body.put("error", Map.of("code", OPERATION_ERROR_CODE, "message", operation.errorMessage()));
        }
        return body;
    }

    // ── Readiness poller (non-mocked mode) ───────────────────────────────────────

    /**
     * Marks each {@code Creating} VM whose container is running {@code Succeeded}. A VM with no container yet is
     * skipped: its container cannot be running, and its PUT holds its lock until the start returns, so waiting on it
     * would stall every other VM's readiness behind one slow image pull.
     */
    private void startReadinessPoller() {
        poller.scheduleAtFixedRate(() -> {
            try {
                scanAll().stream()
                        .filter(vm -> "Creating".equals(vm.getProvisioningState()) && vm.getContainerId() != null)
                        .forEach(vm -> markSucceededOnceRunning(vmId(vm)));
            } catch (Exception e) {
                LOG.error("Error in VM readiness poller", e);
            }
        }, 2, 3, TimeUnit.SECONDS);
    }

    /** Re-reads the VM under its lock, so a request that changed it since the scan is not overwritten. */
    void markSucceededOnceRunning(ArmResourceId id) {
        synchronized (lockFor(id)) {
            Optional<VirtualMachine> found = getVm(id);
            if (found.isEmpty()) {
                return;
            }
            VirtualMachine vm = found.get();
            if ("Creating".equals(vm.getProvisioningState()) && containerManager.isRunning(vm)) {
                vm.setProvisioningState("Succeeded");
                vm.setPowerState(PowerState.RUNNING.code());
                store.put(vm);
                operations.settle(id, VmOperations.Status.SUCCEEDED, null);
                LOG.infov("VM {0} container is running; provisioningState=Succeeded", vm.getName());
            }
        }
    }

    // ── Storage helpers ────────────────────────────────────────────────────────

    private Object lockFor(ArmResourceId id) {
        return vmLocks[Math.floorMod(id.canonicalKey().hashCode(), LOCK_STRIPES)];
    }

    private Optional<VirtualMachine> getVm(ArmResourceId id) {
        return store.get(id).map(ArmResourceStore.Stored::value);
    }

    /** The machine {@code id} names, for a service that works on machines. */
    public Optional<VirtualMachine> machine(ArmResourceId id) {
        return getVm(id);
    }

    /** The machines in {@code scope}, for a service that works on machines. */
    public List<VirtualMachine> machines(ArmScope scope) {
        return store.list(scope).stream().map(ArmResourceStore.Stored::value).toList();
    }

    private List<VirtualMachine> scanAll() {
        return store.all().stream().map(ArmResourceStore.Stored::value).toList();
    }

    private static ArmResourceId vmId(String sub, String rg, String vmName) {
        return ArmResourceId.parse(String.format(
                "/subscriptions/%s/resourceGroups/%s/providers/Microsoft.Compute/virtualMachines/%s",
                sub, rg, vmName)).orElseThrow();
    }

    private static ArmResourceId vmId(VirtualMachine vm) {
        return ArmResourceId.parse(vm.armId()).orElseThrow();
    }

    // ── Path / body parsing helpers ──────────────────────────────────────────────

    private static String extractComputePath(String fullPath) {
        if (fullPath == null) { return ""; }
        return ArmPaths.afterProvider(fullPath, NAMESPACE, fullPath);
    }

    private static String extractSubscriptionId(String fullPath) {
        return segmentAfter(fullPath, "subscriptions");
    }

    private static String extractResourceGroup(String fullPath) {
        return segmentAfter(fullPath, "resourcegroups");
    }

    private static String segmentAfter(String fullPath, String marker) {
        return ArmPaths.segmentAfter(fullPath, marker, "default");
    }

    private static String segment(String path, int index) {
        String[] parts = path.split("[/?]");
        return index < parts.length ? parts[index] : "";
    }

    private static boolean expandsInstanceView(AzureRequest req) {
        String expand = req.queryParams() == null ? null : req.queryParams().get("$expand");
        return expand != null && expand.toLowerCase().contains("instanceview");
    }

    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase();
    }

    private static Map<String, String> parseTags(JsonNode tagsNode) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (tagsNode != null && tagsNode.isObject()) {
            tagsNode.properties().iterator().forEachRemaining(e -> tags.put(e.getKey(), e.getValue().asString()));
        }
        return tags;
    }

    /**
     * Compute returns {@code additionalCapabilities} with only the members that were set, and no
     * object at all when none were. azurerm sends {@code {}} when its block is absent and turns any
     * returned object into a block of {@code false} flags, so echoing {@code {}} plans drift forever.
     */
    private static void dropEmptyAdditionalCapabilities(Map<String, Object> properties) {
        if (properties.get("additionalCapabilities") instanceof Map<?, ?> m && m.isEmpty()) {
            properties.remove("additionalCapabilities");
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> objectToMap(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return new LinkedHashMap<>();
        }
        return MAPPER.convertValue(node, Map.class);
    }

    private JsonNode readBody(InputStream stream) {
        try {
            if (stream == null || stream.available() == 0) { return MAPPER.createObjectNode(); }
            return MAPPER.readTree(stream);
        } catch (Exception e) {
            return MAPPER.createObjectNode();
        }
    }

    // ── Standard ARM error responses ──────────────────────────────────────────────

    private static Response armNotFound(String message) {
        return ArmErrors.notFound(message);
    }

    private static Response badRequest(String message) {
        return ArmErrors.error(400, "InvalidRequest", message);
    }

    private static Response methodNotAllowed() {
        return ArmErrors.error(405, "MethodNotAllowed", "Method not allowed");
    }

    /** Wipes all VM data — used by {@code POST /_floci/state/reset}. */
    public void clear() {
        store.clear();
        extensions.clear();
        disks.clear();
        encryptionSets.clear();
        sqlVms.clear();
        operations.clear();
    }

    // ── StoreIndexSource ────────────────────────────────────────────────

    @Override
    public boolean indexEnabled() {
        return config.services().vm().enabled();
    }


    @Override
    public List<Map<String, Object>> indexEntries(ArmScope scope) {
        return store.list(scope).stream()
                .map(ArmResourceStore.Stored::value)
                .map(vm -> ArmResources.indexEntry(vm.armId(), vm.getName(), TYPE,
                        vm.getLocation(), vm.getTags()))
                .toList();
    }
}
