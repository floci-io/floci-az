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
import io.floci.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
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
 * it when it is read, so a VM write or delete never leaves a disk's record behind. {@link #exclusively} serialises a
 * disk delete against a VM write that attaches disks, so a delete never removes a disk that a VM is being given.</p>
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
    private static final String DEFAULT_SKU = "Standard_LRS";
    /** The {@code DiskStorageAccountTypes} Azure accepts, in the order its refusal lists them. */
    private static final List<String> SKUS = List.of("Premium_LRS", "StandardSSD_LRS", "Premium_ZRS",
        "StandardSSD_ZRS", "Standard_LRS", "UltraSSD_LRS", "PremiumV2_LRS");
    /** {@code sku.tier} as Azure answers it, for the skus it was seen for. */
    private static final Map<String, String> SKU_TIERS = Map.of("Standard_LRS", "Standard", "StandardSSD_LRS",
        "Standard", "StandardSSD_ZRS", "Standard", "Premium_LRS", "Premium", "Premium_ZRS", "Premium");

    private final EmulatorConfig config;
    private final ArmResourceStore<Map<String, Object>> disks;
    private final Object lock = new Object();

    @Inject
    public VmDisks(EmulatorConfig config, StorageFactory factory) {
        this.config = config;
        this.disks = ArmResourceStore.create(factory, "vm-disks", TYPE, documentType(),
            document -> String.valueOf(document.get("id")), key -> false);
    }

    /**
     * One request on the disks of {@code scope}.
     *
     * @param name     the disk's name, or null for the collection
     * @param holderOf the id of the VM a disk id is attached to, if any
     */
    Response handle(AzureRequest req, String method, ArmScope scope, String name,
                    Function<ArmResourceId, Optional<String>> holderOf) {
        if (name == null) {
            if (!"GET".equals(method)) {
                return ArmErrors.error(405, "MethodNotAllowed", "Method not allowed");
            }
            return ok(Map.of("value", disks.list(scope).stream()
                .map(stored -> view(stored.value(), holderOf)).toList()));
        }
        ArmResourceId id = diskId(scope.subscription(), scope.resourceGroup(), name);
        return switch (method) {
            case "PUT" -> put(req, id, holderOf);
            case "GET" -> disks.get(id).map(stored -> ok(view(stored.value(), holderOf))).orElseGet(() -> notFound(id));
            case "PATCH" -> patch(req, id, holderOf);
            case "DELETE" -> exclusively(() -> delete(id, holderOf));
            default -> ArmErrors.error(405, "MethodNotAllowed", "Method not allowed");
        };
    }

    /**
     * {@code Disks_CreateOrUpdate}: 200 for a new disk and for a replaced one, as the spec has no 201. A replaced
     * disk keeps its {@code uniqueId} and {@code timeCreated}, and cannot shrink.
     */
    private Response put(AzureRequest req, ArmResourceId id, Function<ArmResourceId, Optional<String>> holderOf) {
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
        Optional<ArmResourceStore.Stored<Map<String, Object>>> existing = disks.get(id);
        Response shrinks = existing.map(stored -> shrinks(id, stored.value(), properties)).orElse(null);
        if (shrinks != null) {
            return shrinks;
        }
        ArmResourceStore.Written<Map<String, Object>> written = disks.createOrUpdate(id, current -> document(
            current.map(stored -> String.valueOf(stored.get("id"))).orElse(id.id()),
            current.map(stored -> String.valueOf(stored.get("name"))).orElse(id.name()),
            body, properties, current.orElse(null)));
        return ok(view(written.stored().value(), holderOf));
    }

    /**
     * {@code Disks_Update}: the {@code DiskUpdate} members sent replace the stored ones, a member sent as null
     * removes it, and {@code sku} and {@code tags}, when sent, replace those. A disk cannot shrink.
     */
    private Response patch(AzureRequest req, ArmResourceId id, Function<ArmResourceId, Optional<String>> holderOf) {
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
        Optional<ArmResourceStore.Stored<Map<String, Object>>> current = disks.get(id);
        if (current.isEmpty()) {
            return ArmErrors.notFound("The Resource '" + TYPE + "/" + id.name() + "' under resource group '"
                + id.resourceGroup() + "' was not found. For more details please go to "
                + "https://aka.ms/ARMResourceNotFoundFix");
        }
        Response sku = unsupportedSku(body);
        if (sku != null) {
            return sku;
        }
        Map<String, Object> stored = current.get().value();
        Map<String, Object> sent = properties(body);
        Response shrinks = shrinks(id, stored, sent);
        if (shrinks != null) {
            return shrinks;
        }
        Map<String, Object> merged = new LinkedHashMap<>(ArmJson.cast(stored.get("properties")));
        READ_ONLY.forEach(sent::remove);
        sent.forEach((member, value) -> putOrRemove(merged, member, value));
        Map<String, Object> updated = new LinkedHashMap<>(stored);
        if (body.containsKey("sku")) {
            putOrRemove(updated, "sku", body.get("sku"));
        }
        if (body.containsKey("tags")) {
            putOrRemove(updated, "tags", body.get("tags"));
        }
        updated.put("properties", merged);
        return ok(view(disks.put(updated).value(), holderOf));
    }

    /**
     * {@code Disks_Delete}: 200 when a disk was deleted, 204 when there was none, and 409 while a VM has it attached.
     * Azure answers a delete it accepts with 202 and finishes later; the spec allows 200.
     */
    private Response delete(ArmResourceId id, Function<ArmResourceId, Optional<String>> holderOf) {
        Optional<ArmResourceStore.Stored<Map<String, Object>>> current = disks.get(id);
        if (current.isEmpty()) {
            return Response.noContent().build();
        }
        Optional<String> holder = holderOf.apply(current.get().id());
        if (holder.isPresent()) {
            return ArmErrors.error(409, "OperationNotAllowed", "Disk " + current.get().value().get("name")
                + " is attached to VM " + holder.get() + ".");
        }
        disks.delete(id);
        return Response.ok().build();
    }

    /** Runs {@code action} with no disk delete in progress and none starting until it returns. */
    <T> T exclusively(Supplier<T> action) {
        synchronized (lock) {
            return action.get();
        }
    }

    /** Whether the disk {@code id} names exists. */
    boolean exists(ArmResourceId id) {
        return disks.get(id).isPresent();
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
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", "NotFound");
        error.put("message", "Disk " + id.name() + " is not found.");
        error.put("target", sentId);
        return Response.status(404).entity(Map.of("error", error)).type(MediaType.APPLICATION_JSON).build();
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

    /** The 400 for a size below the stored one, which Azure refuses so that no data is lost; or null. */
    private static Response shrinks(ArmResourceId id, Map<String, Object> stored, Map<String, Object> sent) {
        Object before = ArmJson.cast(stored.get("properties")).get(SIZE);
        Object after = sent.get(SIZE);
        if (before instanceof Number was && after instanceof Number now && now.longValue() < was.longValue()) {
            return ArmErrors.error(400, "BadRequest", "The disk/snapshot resource with id " + id.id()
                + " cannot be resized down. Reducing disk/snapshot size is not supported in Azure to prevent data "
                + "loss. If you do need to reduce the size of the disk, please create new snapshot/disks with the "
                + "appropriate size. More information is available at https://aka.ms/AzureDisksFAQ.");
        }
        return null;
    }

    /**
     * The stored disk: the sent members with the read-only ones dropped and Azure's defaults filled in, and the
     * creation time and unique id of {@code previous} when this replaces it.
     */
    private static Map<String, Object> document(String id, String name, Map<String, Object> body,
                                                Map<String, Object> sent, Map<String, Object> previous) {
        Map<String, Object> properties = new LinkedHashMap<>(sent);
        READ_ONLY.forEach(properties::remove);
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
    private static Map<String, Object> view(Map<String, Object> stored,
                                            Function<ArmResourceId, Optional<String>> holderOf) {
        Map<String, Object> disk = new LinkedHashMap<>(stored);
        disk.remove(CREATED);
        disk.remove(UNIQUE_ID);
        Optional<String> holder = ArmResourceId.parse(String.valueOf(stored.get("id"))).flatMap(holderOf);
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

    private static void putOrRemove(Map<String, Object> map, String key, Object value) {
        if (value == null) {
            map.remove(key);
        } else {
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
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", "InvalidParameter");
        error.put("message", message);
        error.put("target", target);
        return Response.status(400).entity(Map.of("error", error)).type(MediaType.APPLICATION_JSON).build();
    }

    @SuppressWarnings("unchecked")
    private static Class<Map<String, Object>> documentType() {
        return (Class<Map<String, Object>>) (Class<?>) Map.class;
    }
}
