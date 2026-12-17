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
import io.floci.az.core.arm.SubscriptionRule;
import io.floci.az.core.directory.AzureDirectory;
import io.floci.az.core.directory.Subscription;
import io.floci.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * {@code Microsoft.Compute/disks} (2023-04-02): managed disks as ARM documents. No storage backs a disk; it is the
 * record a VM's {@code storageProfile} points at.
 *
 * <p>A write answers synchronously with the disk and {@code provisioningState} {@code Succeeded}, where Azure answers
 * 202 and finishes later; the spec allows 200 for both, and the client's poller reads the state from the body. Azure
 * fills in {@code encryption}, {@code networkAccessPolicy} and {@code publicNetworkAccess} on every disk, and these are
 * the defaults it was seen to use, as is {@code Standard_LRS} for a disk sent with no {@code sku}. {@code sku.tier} is
 * the one Azure answers for each sku it was seen for, and is left out for the others. Azure also fills in
 * {@code diskIOPSReadWrite}, {@code diskMBpsReadWrite} and, for a Premium disk, {@code tier}, from a table per sku and
 * size; those are not reproduced, so a disk carries them only when they were sent.</p>
 *
 * <p>Whether a disk is attached is not stored: {@code managedBy} and {@code diskState} come from the VMs that point at
 * it when it is read, so a VM write or delete never leaves a disk's record behind. {@link #exclusively} serialises
 * disk writes and deletes against each other and against a VM write that attaches disks, so a delete never removes a
 * disk that a VM is being given, and a write never checks one version of a disk and stores over another.</p>
 */
@ApplicationScoped
public class VmDisks implements StoreIndexSource {

    static final String TYPE = "Microsoft.Compute/disks";

    /** Members the emulator sets or computes; a client that echoes them back does not set them. */
    private static final List<String> READ_ONLY = List.of("timeCreated", "diskSizeBytes", "uniqueId",
        "provisioningState", "diskState", "shareInfo", "burstingEnabledTime", "propertyUpdatesInProgress",
        "LastOwnershipUpdateTime");
    /** Kept on a stored disk, never answered: when it was created and its {@code uniqueId}. */
    private static final String CREATED = "_timeCreated";
    private static final String UNIQUE_ID = "_uniqueId";
    private static final String SIZE = "diskSizeGB";
    private static final long BYTES_PER_GB = 1L << 30;
    /** The sizes Azure accepts for a disk of the skus it was seen for; its refusal names them. */
    private static final int MIN_SIZE_GB = 1;
    private static final int MAX_SIZE_GB = 32767;
    /** Skus whose larger maximum was not seen: only the lower bound is checked for them. */
    private static final List<String> UNBOUNDED_SKUS = List.of("UltraSSD_LRS", "PremiumV2_LRS");
    private static final String CREATION_DATA = "creationData";
    private static final String DEFAULT_SKU = "Standard_LRS";
    /** The {@code DiskStorageAccountTypes} Azure accepts, in the order its refusal lists them. */
    private static final List<String> SKUS = List.of("Premium_LRS", "StandardSSD_LRS", "Premium_ZRS",
        "StandardSSD_ZRS", "Standard_LRS", "UltraSSD_LRS", "PremiumV2_LRS");
    /** {@code sku.tier} as Azure answers it, for the skus it was seen for. */
    private static final Map<String, String> SKU_TIERS = Map.of("Standard_LRS", "Standard", "StandardSSD_LRS",
        "Standard", "StandardSSD_ZRS", "Standard", "Premium_LRS", "Premium", "Premium_ZRS", "Premium");

    private final EmulatorConfig config;
    private final AzureDirectory directory;
    private final VmDiskEncryptionSets sets;
    private final ArmResourceStore<Map<String, Object>> disks;
    private final Object lock = new Object();

    @Inject
    public VmDisks(EmulatorConfig config, StorageFactory factory, AzureDirectory directory,
                   VmDiskEncryptionSets sets) {
        this.config = config;
        this.directory = directory;
        this.sets = sets;
        this.disks = ArmResourceStore.create(factory, "vm-disks", TYPE, documentType(),
            document -> String.valueOf(document.get("id")), key -> false);
    }

    /**
     * One request on the disks of {@code scope}.
     *
     * @param name    the disk's name, or null for the collection
     * @param holders the id of the VM each attached disk is attached to, keyed by the disk id's
     *                {@link ArmResourceId#canonicalKey()}; read once per request
     */
    Response handle(AzureRequest req, String method, ArmScope scope, String name,
                    Supplier<Map<String, String>> holders) {
        if (name == null) {
            if (!"GET".equals(method)) {
                return ArmErrors.error(405, "MethodNotAllowed", "Method not allowed");
            }
            Map<String, String> attached = holders.get();
            return ok(Map.of("value", disks.list(scope).stream()
                .map(stored -> view(stored.value(), attached)).toList()));
        }
        ArmResourceId id = diskId(scope.subscription(), scope.resourceGroup(), name);
        return switch (method) {
            case "PUT" -> put(req, id, holders);
            case "GET" -> disks.get(id).map(stored -> ok(view(stored.value(), holders.get())))
                .orElseGet(() -> notFound(id));
            case "PATCH" -> patch(req, id, holders);
            case "DELETE" -> exclusively(() -> delete(id, holders));
            default -> ArmErrors.error(405, "MethodNotAllowed", "Method not allowed");
        };
    }

    /**
     * {@code Disks_CreateOrUpdate}: 200 for a new disk and for a replaced one, as the spec has no 201. A replaced
     * disk keeps its {@code uniqueId} and {@code timeCreated}, cannot shrink, and cannot change its
     * {@code creationData}. A {@code Copy} of a disk takes the source's size when it is sent none, and its
     * {@code sourceUniqueId}.
     */
    private Response put(AzureRequest req, ArmResourceId id, Supplier<Map<String, String>> holders) {
        Map<String, Object> body;
        try {
            body = ArmJson.parseBodyStrict(req);
        } catch (ArmJson.InvalidBodyException e) {
            return invalidContent("The request content was invalid and could not be deserialized.");
        }
        Response malformed = malformed(body);
        if (malformed != null) {
            return malformed;
        }
        if (!(body.get("location") instanceof String location) || location.isBlank()) {
            return ArmErrors.error(400, "LocationRequired", "The location property is required for this definition.");
        }
        Map<String, Object> properties = properties(body);
        if (!(properties.get("creationData") instanceof Map<?, ?> creationData)) {
            return invalidParameter("Required parameter 'creationData' is missing (null).", "creationData");
        }
        if (!(creationData.get("createOption") instanceof String createOption)) {
            return invalidParameter("The value of parameter creationData is invalid.", "creationData");
        }
        if ("Empty".equalsIgnoreCase(createOption) && properties.get(SIZE) == null) {
            return invalidParameter("Required parameter 'disk.diskSizeGb' is missing (null).", "disk.diskSizeGb");
        }
        Response sku = unsupportedSku(body);
        if (sku != null) {
            return sku;
        }
        Response size = sizeOutOfRange(body, properties);
        if (size != null) {
            return size;
        }
        Written written = exclusively(() -> {
            Optional<ArmResourceStore.Stored<Map<String, Object>>> existing = disks.get(id);
            Response refused = existing.map(stored -> refusedChange(id, stored.value(), properties)).orElse(null);
            if (refused == null && existing.isEmpty()) {
                refused = copySource(id, properties);
                if (refused == null) {
                    // A copy sent no size takes its source's, which this disk's sku may not allow.
                    refused = sizeOutOfRange(body, properties);
                }
            }
            if (refused == null) {
                refused = sets.diskRefused(id.name(), location, properties);
            }
            if (refused != null) {
                return Written.refusedWith(refused);
            }
            return Written.of(disks.createOrUpdate(id, current -> document(
                current.map(stored -> String.valueOf(stored.get("id"))).orElse(id.id()),
                current.map(stored -> String.valueOf(stored.get("name"))).orElse(id.name()),
                body, properties, current.orElse(null))).stored().value());
        });
        return written.respond(holders);
    }

    /**
     * {@code Disks_Update}: the {@code DiskUpdate} members sent replace the stored ones, and {@code sku} and
     * {@code tags}, when sent, replace those. A member sent as null changes nothing, as Azure was seen to treat it. A
     * disk cannot shrink, and its {@code creationData} cannot change.
     */
    private Response patch(AzureRequest req, ArmResourceId id, Supplier<Map<String, String>> holders) {
        Map<String, Object> body;
        try {
            body = ArmJson.parseBodyStrict(req);
        } catch (ArmJson.InvalidBodyException e) {
            return invalidContent("The request content was invalid and could not be deserialized.");
        }
        Response malformed = malformed(body);
        if (malformed != null) {
            return malformed;
        }
        return exclusively(() -> update(id, body)).respond(holders);
    }

    /** The PATCH's read, checks and write, run with no other disk write in progress. */
    private Written update(ArmResourceId id, Map<String, Object> body) {
        Optional<ArmResourceStore.Stored<Map<String, Object>>> current = disks.get(id);
        if (current.isEmpty()) {
            return Written.refusedWith(ArmErrors.notFound("The Resource '" + TYPE + "/" + id.name()
                + "' under resource group '" + id.resourceGroup() + "' was not found. For more details please go to "
                + "https://aka.ms/ARMResourceNotFoundFix"));
        }
        Response sku = unsupportedSku(body);
        if (sku != null) {
            return Written.refusedWith(sku);
        }
        Map<String, Object> stored = current.get().value();
        Map<String, Object> sent = properties(body);
        Response refused = sizeOutOfRange(body.get("sku") != null ? body : stored, sent);
        if (refused == null) {
            refused = refusedChange(id, stored, sent);
        }
        if (refused == null) {
            refused = sets.diskRefused(id.name(), String.valueOf(stored.get("location")), sent);
        }
        if (refused != null) {
            return Written.refusedWith(refused);
        }
        Map<String, Object> merged = new LinkedHashMap<>(ArmJson.cast(stored.get("properties")));
        READ_ONLY.forEach(sent::remove);
        sent.forEach((member, value) -> putUnlessNull(merged, member, value));
        Map<String, Object> updated = new LinkedHashMap<>(stored);
        putUnlessNull(updated, "sku", body.get("sku"));
        putUnlessNull(updated, "tags", body.get("tags"));
        updated.put("properties", merged);
        return Written.of(disks.put(updated).value());
    }

    /** A disk write's outcome: the disk as stored, or the error that refused it. Answered outside the lock. */
    private record Written(Map<String, Object> disk, Response refused) {
        static Written of(Map<String, Object> disk) {
            return new Written(disk, null);
        }

        static Written refusedWith(Response error) {
            return new Written(null, error);
        }

        Response respond(Supplier<Map<String, String>> holders) {
            return refused != null ? refused : ok(view(disk, holders.get()));
        }
    }

    /**
     * {@code Disks_Delete}: 200 when a disk was deleted, 204 when there was none, and 409 while a VM has it attached.
     * Azure answers a delete it accepts with 202 and finishes later; the spec allows 200.
     */
    private Response delete(ArmResourceId id, Supplier<Map<String, String>> holders) {
        Optional<ArmResourceStore.Stored<Map<String, Object>>> current = disks.get(id);
        if (current.isEmpty()) {
            return Response.noContent().build();
        }
        Optional<String> holder = Optional.ofNullable(holders.get().get(current.get().id().canonicalKey()));
        if (holder.isPresent()) {
            return ArmErrors.error(409, "OperationNotAllowed", "Disk " + current.get().value().get("name")
                + " is attached to VM " + holder.get() + ".");
        }
        disks.delete(id);
        return Response.ok().build();
    }

    /** Runs {@code action} with no disk write or delete in progress and none starting until it returns. */
    <T> T exclusively(Supplier<T> action) {
        synchronized (lock) {
            return action.get();
        }
    }

    /** The ids of the disks that name the disk encryption set {@code set}, in order. */
    List<String> encryptedWith(ArmResourceId set) {
        return disks.all().stream()
            .filter(stored -> VmDiskEncryptionSets.setOf(stored.value())
                .filter(named -> named.canonicalKey().equals(set.canonicalKey())).isPresent())
            .map(stored -> String.valueOf(stored.value().get("id")))
            .sorted(String.CASE_INSENSITIVE_ORDER)
            .toList();
    }

    /** The location of the disk {@code id} names, when it exists. */
    Optional<String> location(ArmResourceId id) {
        return disks.get(id).map(stored -> String.valueOf(stored.value().get("location")));
    }

    /** Whether the disk {@code id} names lets more than one VM attach it: its {@code maxShares} is above 1. */
    boolean shareable(ArmResourceId id) {
        return disks.get(id).map(stored -> ArmJson.cast(stored.value().get("properties")).get("maxShares"))
            .filter(Number.class::isInstance).map(Number.class::cast)
            .filter(shares -> shares.longValue() > 1).isPresent();
    }

    /**
     * The refusal of a VM write in {@code vm}'s subscription that attaches the disk {@code disk} of another, or null:
     * an attach is a write on the disk, so Azure answers 403 when it cannot find that subscription, and the emulator
     * refuses it as it refuses any write there when the subscription does not allow writes.
     */
    Response linkRefused(ArmResourceId vm, ArmResourceId disk) {
        if (disk.subscriptionId().equalsIgnoreCase(vm.subscriptionId())) {
            return null;
        }
        Optional<Subscription> linked = directory.subscription(disk.subscriptionId());
        if (linked.isEmpty()) {
            return ArmErrors.error(403, "LinkedAuthorizationFailed", "The client has permission to perform action '"
                + TYPE + "/write' on scope '" + vm.id() + "', however the linked subscription '"
                + disk.subscriptionId() + "' was not found. ");
        }
        return linked.get().state().allowsWrites() ? null : SubscriptionRule.readOnly(linked.get());
    }

    /** The size in GB of the disk {@code id} names, when it exists and has one. */
    Optional<Number> sizeGb(ArmResourceId id) {
        return disks.get(id).map(stored -> ArmJson.cast(stored.value().get("properties")).get(SIZE))
            .filter(Number.class::isInstance).map(Number.class::cast);
    }

    /**
     * The 404 a VM write gets for a data disk to attach that does not exist, as Azure answers it: {@code target} is
     * the disk's id as the VM gave it.
     */
    static Response attachTargetNotFound(String sentId, ArmResourceId id) {
        return error(404, "NotFound", "Disk " + id.name() + " is not found.", sentId);
    }

    /** The 404 for a data disk sent with no {@code managedDisk.id}, whose name names no disk: Azure gives the id. */
    static Response attachByNameNotFound(ArmResourceId id) {
        return error(404, "NotFound", "Disk " + id.id() + " is not found.", id.id());
    }

    /** The 400 for a data disk to attach that names an existing disk but sends no {@code managedDisk}. */
    static Response managedDiskMissing() {
        return invalidParameter("Required parameter 'dataDisk.managedDisk' is missing (null).", "dataDisk.managedDisk");
    }

    /** The 400 for a {@code managedDisk.id} that names a resource that is not a disk, as Azure answers it. */
    static Response notADisk(String target) {
        return error(400, "InvalidParameter", "Entity not of expected type", target);
    }

    /** The 409 for a disk to attach that the VM {@code holder} has attached, as Azure answers it. */
    static Response attachedElsewhere(ArmResourceId id, String holder) {
        return error(409, "ConflictingUserInput", "A disk with name " + id.name() + " already exists in Resource "
            + "Group " + id.resourceGroup().toUpperCase(Locale.ROOT) + " and is attached to VM " + holder + ". "
            + "'Name' is an optional property for a disk and a unique name will be generated if not provided.", id.id());
    }

    void clear() {
        disks.clear();
    }

    @Override
    public boolean indexEnabled() {
        return config.services().vm().enabled();
    }

    /** Disks joined the index after the default listings were pinned, so they show only in the full one. */
    @Override
    public boolean inDefaultListing() {
        return false;
    }

    @Override
    public List<Map<String, Object>> indexEntries(ArmScope scope) {
        return disks.list(scope).stream().map(stored -> {
            Map<String, Object> disk = stored.value();
            return ArmResources.indexEntry(String.valueOf(disk.get("id")), String.valueOf(disk.get("name")), TYPE,
                String.valueOf(disk.get("location")), tagsOf(disk));
        }).toList();
    }

    static ArmResourceId diskId(String sub, String rg, String name) {
        return ArmResourceId.parse(String.format("/subscriptions/%s/resourceGroups/%s/providers/%s/%s", sub, rg,
            TYPE, name)).orElseThrow();
    }

    /**
     * The refusal of a write to the existing disk {@code stored}, or null: 409 for a {@code creationData} that is not
     * the stored one, and 400 for a size below the stored one, which Azure refuses so that no data is lost. A
     * {@code creationData} member that is not sent, or is sent as null, is not a change.
     */
    private static Response refusedChange(ArmResourceId id, Map<String, Object> stored, Map<String, Object> sent) {
        Map<String, Object> properties = ArmJson.cast(stored.get("properties"));
        if (sent.get(CREATION_DATA) instanceof Map<?, ?> creationData
                && properties.get(CREATION_DATA) instanceof Map<?, ?> was
                && !creationData.entrySet().stream().allMatch(member -> member.getValue() == null
                    || sameValue(member.getValue(), was.get(member.getKey())))) {
            return error(409, "PropertyChangeNotAllowed", "Changing property '" + CREATION_DATA + "' is not allowed.",
                CREATION_DATA);
        }
        Object before = properties.get(SIZE);
        Object after = sent.get(SIZE);
        if (before instanceof Number was && after instanceof Number now && now.longValue() < was.longValue()) {
            return ArmErrors.error(400, "BadRequest", "The disk/snapshot resource with id " + id.id()
                + " cannot be resized down. Reducing disk/snapshot size is not supported in Azure to prevent data "
                + "loss. If you do need to reduce the size of the disk, please create new snapshot/disks with the "
                + "appropriate size. More information is available at https://aka.ms/AzureDisksFAQ.");
        }
        return null;
    }

    /** Strings compare without case, as Azure's enum members do; anything else compares equal. */
    private static boolean sameValue(Object sent, Object stored) {
        if (sent instanceof String text && stored instanceof String was) {
            return text.equalsIgnoreCase(was);
        }
        return sent.equals(stored);
    }

    /**
     * For a new {@code Copy} of a disk the emulator holds: 404 when the source does not exist, 400 when the size sent
     * is below the source's, and otherwise null, with the source's size put in {@code properties} when none was sent
     * and its {@code uniqueId} as {@code creationData.sourceUniqueId}. A source that is not a disk is not checked.
     */
    private Response copySource(ArmResourceId id, Map<String, Object> properties) {
        Map<String, Object> creationData = new LinkedHashMap<>(ArmJson.cast(properties.get(CREATION_DATA)));
        if (!"Copy".equalsIgnoreCase(String.valueOf(creationData.get("createOption")))
                || !(creationData.get("sourceResourceId") instanceof String sourceId)) {
            return null;
        }
        Optional<ArmResourceId> source = ArmResourceId.parse(sourceId)
            .filter(parsed -> TYPE.equalsIgnoreCase(parsed.typePath()) && parsed.name() != null);
        if (source.isEmpty()) {
            return null;
        }
        Optional<ArmResourceStore.Stored<Map<String, Object>>> found = disks.get(source.get());
        if (found.isEmpty()) {
            return ArmErrors.error(404, "NotFound", "Resource " + source.get().name() + " is not found.");
        }
        Object sourceSize = ArmJson.cast(found.get().value().get("properties")).get(SIZE);
        if (sourceSize instanceof Number was && properties.get(SIZE) instanceof Number now
                && now.longValue() < was.longValue()) {
            return invalidParameter("Resource " + id.id() + " which is target of a copy cannot have a smaller size "
                + "than the source resource " + source.get().id(), "disk.diskSizeGb");
        }
        if (properties.get(SIZE) == null && sourceSize != null) {
            properties.put(SIZE, sourceSize);
        }
        creationData.put("sourceUniqueId", found.get().value().get(UNIQUE_ID));
        properties.put(CREATION_DATA, creationData);
        return null;
    }

    /**
     * The 400 for a {@code diskSizeGB} Azure refuses, or null: one that is not a 32-bit integer, and one outside the
     * range Azure accepts. {@code disk} is the body of a PUT, or the stored disk a PATCH applies to, for its sku.
     */
    private static Response sizeOutOfRange(Map<String, Object> disk, Map<String, Object> sent) {
        if (!(sent.get(SIZE) instanceof Number size)) {
            return null;
        }
        long value = size.longValue();
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            return error(400, "BadRequest", "JSON integer " + value + " is too large or small for an Int32. Path "
                + "'properties." + SIZE + "'.", "diskDescription.properties." + SIZE);
        }
        String sku = disk.get("sku") instanceof Map<?, ?> named ? String.valueOf(named.get("name")) : DEFAULT_SKU;
        if (value < MIN_SIZE_GB || (value > MAX_SIZE_GB && !UNBOUNDED_SKUS.contains(sku))) {
            return invalidParameter("The value " + value + " of parameter 'disk.diskSizeGb' is out of range. The value "
                + "must be between '" + MIN_SIZE_GB + "' and '" + MAX_SIZE_GB + "', inclusive.", "disk.diskSizeGb");
        }
        return null;
    }

    /**
     * The stored disk: the sent members with the read-only ones dropped and Azure's defaults filled in. When this
     * replaces {@code previous}, it keeps that disk's creation time, unique id, size when none is sent, and the
     * {@code creationData} members not sent, such as {@code sourceUniqueId}, since a replacement cannot change them.
     */
    private static Map<String, Object> document(String id, String name, Map<String, Object> body,
                                                Map<String, Object> sent, Map<String, Object> previous) {
        Map<String, Object> properties = new LinkedHashMap<>(sent);
        READ_ONLY.forEach(properties::remove);
        if (previous != null) {
            Map<String, Object> was = ArmJson.cast(previous.get("properties"));
            if (properties.get(SIZE) == null && was.get(SIZE) != null) {
                properties.put(SIZE, was.get(SIZE));
            }
            if (was.get(CREATION_DATA) instanceof Map<?, ?> created) {
                Map<String, Object> creationData = new LinkedHashMap<>(ArmJson.cast(created));
                ArmJson.cast(properties.get(CREATION_DATA)).forEach((member, value) ->
                    putUnlessNull(creationData, member, value));
                properties.put(CREATION_DATA, creationData);
            }
        }
        properties.putIfAbsent("encryption", new LinkedHashMap<>(Map.of("type", "EncryptionAtRestWithPlatformKey")));
        properties.putIfAbsent("networkAccessPolicy", "AllowAll");
        properties.putIfAbsent("publicNetworkAccess", "Enabled");

        Map<String, Object> disk = new LinkedHashMap<>();
        disk.put("id", id);
        disk.put("name", name);
        disk.put("type", TYPE);
        disk.put("location", body.get("location"));
        for (String member : List.of("tags", "sku", "zones", "extendedLocation")) {
            if (body.get(member) != null) {
                disk.put(member, body.get(member));
            }
        }
        disk.putIfAbsent("sku", new LinkedHashMap<>(Map.of("name", DEFAULT_SKU)));
        disk.put("properties", properties);
        disk.put(CREATED, previous != null ? previous.get(CREATED)
            : OffsetDateTime.now(ZoneOffset.UTC).toString());
        disk.put(UNIQUE_ID, previous != null ? previous.get(UNIQUE_ID) : UUID.randomUUID().toString());
        return disk;
    }

    /** A stored disk as ARM answers it, with what the emulator keeps or computes in place of its own markers. */
    private static Map<String, Object> view(Map<String, Object> stored, Map<String, String> holders) {
        Map<String, Object> disk = new LinkedHashMap<>(stored);
        disk.remove(CREATED);
        disk.remove(UNIQUE_ID);
        Optional<String> holder = ArmResourceId.parse(String.valueOf(stored.get("id")))
            .map(parsed -> holders.get(parsed.canonicalKey()));
        holder.ifPresent(vm -> disk.put("managedBy", vm));
        if (stored.get("sku") instanceof Map<?, ?> sent) {
            Map<String, Object> sku = new LinkedHashMap<>();
            sku.put("name", sent.get("name"));
            String tier = SKU_TIERS.get(String.valueOf(sent.get("name")));
            if (tier != null) {
                sku.put("tier", tier);
            }
            disk.put("sku", sku);
        }

        Map<String, Object> properties = new LinkedHashMap<>(ArmJson.cast(stored.get("properties")));
        properties.put("timeCreated", stored.get(CREATED));
        properties.put("provisioningState", "Succeeded");
        properties.put("diskState", holder.isPresent() ? "Attached" : "Unattached");
        if (properties.get(SIZE) instanceof Number size) {
            properties.put("diskSizeBytes", size.longValue() * BYTES_PER_GB);
        }
        properties.put("uniqueId", stored.get(UNIQUE_ID));
        disk.put("properties", properties);
        return disk;
    }

    /** A 400 when a member that must be an object, a string or a whole number is sent as something else. */
    private static Response malformed(Map<String, Object> body) {
        for (String member : List.of("properties", "tags", "sku")) {
            Object value = body.get(member);
            if (value != null && !(value instanceof Map<?, ?>)) {
                return invalidContent("The property '" + member + "' must be an object.");
            }
        }
        if (body.get("tags") instanceof Map<?, ?> tags && !tags.values().stream().allMatch(String.class::isInstance)) {
            return invalidContent("Every value of 'tags' must be a string.");
        }
        if (body.get("location") != null && !(body.get("location") instanceof String)) {
            return invalidContent("The property 'location' must be a string.");
        }
        Object size = properties(body).get(SIZE);
        if (size != null && !(size instanceof Integer || size instanceof Long)) {
            return invalidContent("The property '" + SIZE + "' must be a whole number.");
        }
        return null;
    }

    /** The 400 for a {@code sku.name} Azure does not offer for disks, or null when none is sent or it is one. */
    private static Response unsupportedSku(Map<String, Object> body) {
        if (!(body.get("sku") instanceof Map<?, ?> sku) || sku.get("name") == null) {
            return null;
        }
        Object name = sku.get("name");
        if (name instanceof String known && SKUS.contains(known)) {
            return null;
        }
        return invalidParameter("SKU " + name + " is not supported for resource type Disk in this region. "
            + "Supported SKUs for this region are " + String.join(",", SKUS), "sku");
    }

    private static Map<String, Object> properties(Map<String, Object> body) {
        return body.get("properties") instanceof Map<?, ?> ? new LinkedHashMap<>(ArmJson.cast(body.get("properties")))
            : new LinkedHashMap<>();
    }

    private static Map<String, String> tagsOf(Map<String, Object> disk) {
        if (!(disk.get("tags") instanceof Map<?, ?> tags)) {
            return null;
        }
        Map<String, String> strings = new LinkedHashMap<>();
        tags.forEach((key, value) -> strings.put(String.valueOf(key), String.valueOf(value)));
        return strings;
    }

    private static void putUnlessNull(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    private static Response ok(Map<String, Object> body) {
        return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
    }

    private static Response notFound(ArmResourceId id) {
        return ArmErrors.error(404, "NotFound", "Disk " + id.name() + " is not found.");
    }

    private static Response invalidContent(String message) {
        return ArmErrors.error(400, "InvalidRequestContent", message);
    }

    private static Response invalidParameter(String message, String target) {
        return error(400, "InvalidParameter", message, target);
    }

    /** Compute's error envelope, which names a {@code target}. */
    private static Response error(int status, String code, String message, String target) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        error.put("target", target);
        return Response.status(status).entity(Map.of("error", error)).type(MediaType.APPLICATION_JSON).build();
    }

    @SuppressWarnings("unchecked")
    private static Class<Map<String, Object>> documentType() {
        return (Class<Map<String, Object>>) (Class<?>) Map.class;
    }
}
