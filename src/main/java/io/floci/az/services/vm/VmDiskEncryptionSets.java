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
import io.floci.az.services.managedidentity.ArmIdentities;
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
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code Microsoft.Compute/diskEncryptionSets} (2022-03-02, the version azurerm uses): disk encryption sets as ARM
 * documents. A set names the Key Vault key its disks are to be encrypted with; the emulator keeps the record and never
 * reaches the key or its vault, so no key access is checked and no disk is encrypted.
 *
 * <p>Every refusal is the one Azure answered the same request with. Azure answers a write or a delete it accepts with
 * 202 and finishes it within a second; the spec allows 200, and the emulator answers that with the finished set, as
 * {@link VmDisks} does. Azure fills in {@code encryptionType}, {@code EncryptionAtRestWithCustomerKey} when none is
 * sent, answers it in the spec's spelling whatever its case, and drops the read-only members a client echoes back.
 * {@code rotationToLatestKeyVersionEnabled} and {@code federatedClientId} are answered only when they were sent.</p>
 *
 * <p>A set and the disks that name it are written under {@link VmDisks#exclusively}: a disk never names a set that is
 * being deleted, and a set is never deleted while a disk is being given it.</p>
 */
@ApplicationScoped
public class VmDiskEncryptionSets implements StoreIndexSource {

    static final String TYPE = "Microsoft.Compute/diskEncryptionSets";
    static final String CUSTOMER_KEY = "EncryptionAtRestWithCustomerKey";
    private static final String PLATFORM_KEY = "EncryptionAtRestWithPlatformKey";
    /** The disk {@code EncryptionType} values that take a set. */
    private static final List<String> DISK_CUSTOMER_TYPES = List.of(CUSTOMER_KEY,
        "EncryptionAtRestWithPlatformAndCustomerKeys");
    /** Every disk {@code EncryptionType} value, in the spec's spelling. */
    private static final List<String> DISK_TYPES = List.of(PLATFORM_KEY, CUSTOMER_KEY,
        "EncryptionAtRestWithPlatformAndCustomerKeys");

    /** The {@code DiskEncryptionSetType} values, in the spec's spelling. */
    private static final List<String> ENCRYPTION_TYPES = List.of(CUSTOMER_KEY,
        "EncryptionAtRestWithPlatformAndCustomerKeys", "ConfidentialVmEncryptedWithCustomerKey");
    /** Members Azure sets or computes; a client that echoes them back does not set them. */
    private static final List<String> READ_ONLY = List.of("previousKeys", "provisioningState",
        "lastKeyRotationTimestamp", "autoKeyRotationError");
    /** Names Azure accepts: 1 to 80 letters, digits, underscores, periods and hyphens, from a letter or digit. */
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,79}(?<!-)");
    /** A versioned Key Vault key URL, {@code https://<vault>/keys/<name>/<version>}. */
    private static final Pattern KEY_URL = Pattern.compile("https://([^/?#.]+)[^/?#]*/keys/[^/?#]+/[^/?#]+/?",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern GUID = Pattern.compile(
        "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final String PROPERTIES = "properties";
    private static final String IDENTITY = "identity";
    private static final String ACTIVE_KEY = "activeKey";
    private static final String KEY_URL_MEMBER = "keyUrl";
    private static final String SOURCE_VAULT = "sourceVault";
    private static final String ENCRYPTION_TYPE = "encryptionType";
    private static final String ROTATION = "rotationToLatestKeyVersionEnabled";
    private static final String SET_ID = "diskEncryptionSetId";
    private static final String KEY_VAULT_FORMAT = "/subscriptions/<subscriptionId>/resourceGroups/<resourceGroupName>"
        + "/providers/Microsoft.KeyVault/(vaults|managedHSMs)/<vaultName>";
    private static final String TARGET = "diskEncryptionSet.properties.";

    private final EmulatorConfig config;
    private final ArmIdentities identities;
    private final AzureDirectory directory;
    private final ArmResourceStore<Map<String, Object>> sets;

    @Inject
    public VmDiskEncryptionSets(EmulatorConfig config, StorageFactory factory, ArmIdentities identities,
                                AzureDirectory directory) {
        this.config = config;
        this.identities = identities;
        this.directory = directory;
        this.sets = ArmResourceStore.create(factory, "vm-disk-encryption-sets", TYPE, documentType(),
            document -> String.valueOf(document.get("id")), key -> false);
    }

    /**
     * One request on the disk encryption sets of {@code scope}.
     *
     * @param name       the set's name, or null for the collection
     * @param associated whether the request is for the set's {@code associatedResources}
     * @param users      the ids of the disks that name a set, given the set's id, in the order to answer them
     * @param exclusive  runs an action with no disk write in progress: {@link VmDisks#exclusively}
     */
    Response handle(AzureRequest req, String method, ArmScope scope, String name, boolean associated,
                    Function<ArmResourceId, List<String>> users, Exclusive exclusive) {
        if (name == null) {
            if (!"GET".equals(method)) {
                return ArmErrors.error(405, "MethodNotAllowed", "Method not allowed");
            }
            return ok(Map.of("value", sets.list(scope).stream().map(stored -> view(stored.value())).toList()));
        }
        ArmResourceId id = setId(scope.subscription(), scope.resourceGroup(), name);
        if (associated) {
            if (!"GET".equals(method)) {
                return ArmErrors.error(405, "MethodNotAllowed", "Method not allowed");
            }
            return exclusive.run(() -> sets.get(id).map(stored -> ok(Map.of("value", users.apply(stored.id())
                .stream().map(VmDiskEncryptionSets::associatedId).toList()))).orElseGet(() -> notFound(id)));
        }
        return switch (method) {
            case "PUT" -> put(req, id, exclusive);
            case "GET" -> sets.get(id).map(stored -> ok(view(stored.value()))).orElseGet(() -> notFound(id));
            case "PATCH" -> patch(req, id, exclusive);
            case "DELETE" -> exclusive.run(() -> delete(id, users));
            default -> ArmErrors.error(405, "MethodNotAllowed", "Method not allowed");
        };
    }

    /** {@link VmDisks#exclusively}, as the handler hands it over. */
    @FunctionalInterface
    interface Exclusive {
        Response run(Supplier<Response> action);
    }

    /**
     * {@code DiskEncryptionSets_CreateOrUpdate}. A new set needs an identity. A replaced set keeps its identity's
     * principal, cannot change its {@code encryptionType}, and may drop its identity, but not while changing its key.
     */
    private Response put(AzureRequest req, ArmResourceId id, Exclusive exclusive) {
        Map<String, Object> body;
        try {
            body = ArmJson.parseBodyStrict(req);
        } catch (ArmJson.InvalidBodyException e) {
            return invalidContent("The request content was invalid and could not be deserialized.");
        }
        Response refused = malformed(body, true);
        if (refused == null) {
            refused = vaultLinkRefused(id, body);
        }
        if (refused != null) {
            return refused;
        }
        if (!(body.get("location") instanceof String location) || location.isBlank()) {
            return ArmErrors.error(400, "LocationRequired", "The location property is required for this definition.");
        }
        if (!NAME.matcher(id.name()).matches()) {
            return invalidParameter("The value of parameter diskEncryptionSet.name is invalid.", "diskEncryptionSet.name");
        }
        if (body.get(IDENTITY) == null) {
            return invalidParameter("Required parameter 'ResourceIdentity' is missing (null).", "ResourceIdentity");
        }
        if (!(body.get(PROPERTIES) instanceof Map<?, ?>)) {
            return invalidParameter("Required parameter 'EncryptionSetProperties' is missing (null).",
                "EncryptionSetProperties");
        }
        Map<String, Object> properties = new LinkedHashMap<>(ArmJson.cast(body.get(PROPERTIES)));
        if (properties.get(ACTIVE_KEY) == null) {
            return invalidParameter("Required parameter '" + TARGET + ACTIVE_KEY + "' is missing (null).",
                TARGET + ACTIVE_KEY);
        }
        refused = keyRefused(ArmJson.cast(properties.get(ACTIVE_KEY)));
        if (refused == null) {
            refused = federatedClientRefused(properties);
        }
        if (refused != null) {
            return refused;
        }
        return exclusive.run(() -> {
            Optional<ArmResourceStore.Stored<Map<String, Object>>> existing = sets.get(id);
            Response change;
            if (existing.isPresent()) {
                change = refusedChange(id, existing.get().value(), body, properties);
            } else if (ArmIdentities.NONE.equals(identityType(body))) {
                change = ArmErrors.error(400, "BadRequest",
                    "ResourceIdentity Type must be provided and set to 'SystemAssigned' and/or 'UserAssigned'.");
            } else {
                change = null;
            }
            if (change != null) {
                return change;
            }
            Map<String, Object> previous = existing.map(ArmResourceStore.Stored::value).orElse(null);
            return ok(view(sets.put(document(id, location, body, properties, previous, req)).value()));
        });
    }

    /**
     * {@code DiskEncryptionSets_Update}: the {@code DiskEncryptionSetUpdate} members sent replace the stored ones, and
     * {@code tags} and {@code identity}, when sent, replace those; an identity of {@code None} removes it. A member
     * sent as null changes nothing, as Azure was seen to treat {@code activeKey}.
     */
    private Response patch(AzureRequest req, ArmResourceId id, Exclusive exclusive) {
        Map<String, Object> body;
        try {
            body = ArmJson.parseBodyStrict(req);
        } catch (ArmJson.InvalidBodyException e) {
            return invalidContent("The request content was invalid and could not be deserialized.");
        }
        Response refused = malformed(body, false);
        if (refused == null) {
            refused = vaultLinkRefused(id, body);
        }
        if (refused != null) {
            return refused;
        }
        return exclusive.run(() -> update(req, id, body));
    }

    /**
     * The 400 Azure answers a PATCH whose identity is user-assigned and names none: ARM passes the identity on, and
     * the managed identity service refuses it.
     */
    private static Response identityOperationRefused(ArmResourceId id, Map<String, Object> body) {
        if (!(body.get(IDENTITY) instanceof Map<?, ?> identity) || !namesNoUserIdentity(ArmJson.cast(identity))) {
            return null;
        }
        return ArmErrors.error(400, "FailedIdentityOperation", "Identity operation for resource '" + id.id()
            + "' failed with error 'Failed to perform resource identity operation. Status: 'BadRequest'. Response: "
            + "'{\"error\":{\"code\":\"BadRequest\",\"message\":\"The request format was unexpected : Request "
            + "requires identities to be assigned.\"}}'.'.");
    }

    /** Whether an identity is user-assigned and names no user-assigned identity. */
    private static boolean namesNoUserIdentity(Map<String, Object> identity) {
        return ArmIdentities.type(identity.get("type")).filter(known -> known.endsWith(ArmIdentities.USER_ASSIGNED))
            .isPresent() && !(identity.get("userAssignedIdentities") instanceof Map<?, ?> named && !named.isEmpty());
    }

    private Response update(AzureRequest req, ArmResourceId id, Map<String, Object> body) {
        Optional<ArmResourceStore.Stored<Map<String, Object>>> current = sets.get(id);
        if (current.isEmpty()) {
            return notFound(id);
        }
        Map<String, Object> stored = current.get().value();
        Map<String, Object> sent = body.get(PROPERTIES) instanceof Map<?, ?> named
            ? new LinkedHashMap<>(ArmJson.cast(named)) : new LinkedHashMap<>();
        Response refused = identityOperationRefused(current.get().id(), body);
        if (refused == null && sent.get(ACTIVE_KEY) instanceof Map<?, ?> key) {
            refused = keyRefused(ArmJson.cast(key));
        }
        if (refused == null) {
            refused = federatedClientRefused(sent);
        }
        if (refused == null) {
            refused = typeChangeRefused(ArmJson.cast(stored.get(PROPERTIES)), sent);
        }
        if (refused != null) {
            return refused;
        }
        Map<String, Object> properties = new LinkedHashMap<>(ArmJson.cast(stored.get(PROPERTIES)));
        READ_ONLY.forEach(sent::remove);
        sent.remove(ENCRYPTION_TYPE);
        coerceRotation(sent);
        sent.forEach((member, value) -> {
            if (value != null) {
                properties.put(member, ACTIVE_KEY.equals(member) ? activeKey(ArmJson.cast(value)) : value);
            }
        });
        Map<String, Object> updated = new LinkedHashMap<>(stored);
        if (body.get("tags") != null) {
            updated.put("tags", body.get("tags"));
        }
        if (body.containsKey(IDENTITY) && body.get(IDENTITY) != null) {
            Map<String, Object> identity = identities.resolve(body.get(IDENTITY), ArmJson.cast(stored.get(IDENTITY)),
                req.scope());
            if (identity == null) {
                updated.remove(IDENTITY);
            } else {
                updated.put(IDENTITY, identity);
            }
        }
        updated.put(PROPERTIES, properties);
        return ok(view(sets.put(ordered(updated)).value()));
    }

    /**
     * {@code DiskEncryptionSets_Delete}: 200 when a set was deleted, 204 when there was none, and 409 while a disk
     * names it.
     */
    private Response delete(ArmResourceId id, Function<ArmResourceId, List<String>> users) {
        Optional<ArmResourceStore.Stored<Map<String, Object>>> current = sets.get(id);
        if (current.isEmpty()) {
            return Response.noContent().build();
        }
        List<String> disks = users.apply(current.get().id());
        if (!disks.isEmpty()) {
            return inUse(current.get().value(), disks);
        }
        sets.delete(id);
        return Response.ok().build();
    }

    /**
     * The refusal Azure answers a disk write with for its {@code encryption}, or null, in which case a disk that names
     * a set has its {@code encryption} put in {@code properties} as Azure stores it: the type it was sent, or the
     * set's when it was sent none, in the spec's spelling, and the set's id with its resource group in capitals, as
     * Azure answers it. A disk that names no set has its type put in the spec's spelling. Each refusal was seen on
     * Azure:
     * <ul>
     *   <li>a {@code diskEncryptionSetId} that is not a string: 400 {@code LinkedAuthorizationFailed};</li>
     *   <li>a set in a subscription ARM cannot find: 403 {@code LinkedAuthorizationFailed};</li>
     *   <li>an {@code encryption} that is not an object, or a type that is not an {@code EncryptionType}, whether or
     *   not a set is named: 400 {@code BadRequest};</li>
     *   <li>a {@code diskEncryptionSetId} that is not a resource id: 400 {@code LinkedInvalidPropertyId};</li>
     *   <li>a platform key with a set, or a customer key with none: 400 {@code InvalidParameter};</li>
     *   <li>an id of something that is not a set: 400 {@code BadRequest};</li>
     *   <li>a set that does not exist, or is in another region: 400 {@code BadRequest};</li>
     *   <li>a type that is not the set's: 400 {@code BadRequest};</li>
     *   <li>a set with no managed identity: 409 {@code OperationNotAllowed}.</li>
     * </ul>
     * Azure also refuses a set whose identity cannot reach its key; the emulator does not reach the key, so it does not.
     *
     * @param disk       the disk's id
     * @param location   the disk's location
     * @param properties the disk's properties as sent; its {@code encryption} is replaced when it names a set
     */
    Response diskRefused(ArmResourceId disk, String location, Map<String, Object> properties) {
        Object encryption = properties.get("encryption");
        if (encryption == null) {
            return null;
        }
        Response linked = setLinkRefused(disk, encryption);
        if (linked != null) {
            return linked;
        }
        if (!(encryption instanceof Map<?, ?> sent)) {
            return error(400, "BadRequest", "Error converting value " + jsonValue(encryption) + " to type "
                + "'Microsoft.WindowsAzure.DiskRP.DiskService.API.Encryption'. Path 'properties.encryption'.",
                "diskDescription.properties.encryption");
        }
        Object sentType = sent.get("type");
        Optional<String> knownType = DISK_TYPES.stream()
            .filter(type -> sentType instanceof String text && type.equalsIgnoreCase(text)).findFirst();
        if (sentType != null && knownType.isEmpty()) {
            return error(400, "BadRequest", "Error converting value " + jsonValue(sentType) + " to type 'System."
                + "Nullable`1[Microsoft.WindowsAzure.DiskRP.DiskService.API.EncryptionType]'. Path 'properties."
                + "encryption.type'.", "diskDescription.properties.encryption.type");
        }
        String setId = (String) sent.get(SET_ID);
        if (setId != null) {
            Optional<ArmResourceId> parsed = ArmResourceId.parse(setId);
            if (parsed.isEmpty() || parsed.get().subscriptionId() == null) {
                return ArmErrors.error(400, "LinkedInvalidPropertyId", "Property id '" + setId + "' at path "
                    + "'properties.encryption.diskEncryptionSetId' is invalid. Expect fully qualified resource Id that "
                    + "start with '/subscriptions/{subscriptionId}' or '/providers/{resourceProviderNamespace}/'.");
            }
        }
        boolean platformKey = knownType.filter(PLATFORM_KEY::equals).isPresent();
        if (platformKey && setId != null) {
            return ArmErrors.error(400, "InvalidParameter", "Resource '" + disk.name() + "' encrypted with platform key "
                + "has disk encryption set id specified.");
        }
        Optional<String> customerType = knownType.filter(DISK_CUSTOMER_TYPES::contains);
        if (customerType.isPresent() && setId == null) {
            return ArmErrors.error(400, "InvalidParameter", "Resource " + disk.name() + " encrypted with customer "
                + "managed key has disk encryption set missing resource id");
        }
        if (setId == null) {
            knownType.ifPresent(type -> properties.put("encryption", new LinkedHashMap<>(Map.of("type", type))));
            return null;
        }
        ArmResourceId id = ArmResourceId.parse(setId).orElseThrow();
        if (!TYPE.equalsIgnoreCase(id.typePath()) || id.name() == null) {
            return ArmErrors.error(400, "BadRequest", "Id " + setId + " is not a valid resource reference.");
        }
        Optional<ArmResourceStore.Stored<Map<String, Object>>> found = sets.get(id);
        if (found.isEmpty() || !sameLocation(String.valueOf(found.get().value().get("location")), location)) {
            return ArmErrors.error(400, "BadRequest", "DiskEncryptionSet '" + setId + "' was not found.");
        }
        Map<String, Object> set = found.get().value();
        String type = customerType.orElse(encryptionType(set));
        if (!type.equals(encryptionType(set))) {
            return ArmErrors.error(400, "BadRequest", "The type of the Disk Encryption Set in the request is '" + type
                + "', but this Disk Encryption Set was created with type '" + encryptionType(set) + "'.");
        }
        if (!(set.get(IDENTITY) instanceof Map<?, ?>)) {
            return ArmErrors.error(409, "OperationNotAllowed", "Unable to apply encryption using disk encryption set '"
                + setId + "' which has its managed identity disabled. Please update disk encryption set '" + setId
                + "' by enabling system-assigned managed identity on the resource.");
        }
        Map<String, Object> named = new LinkedHashMap<>();
        named.put("type", type);
        named.put(SET_ID, "/subscriptions/" + found.get().id().subscriptionId() + "/resourceGroups/"
            + found.get().id().resourceGroup().toUpperCase(Locale.ROOT) + "/providers/" + TYPE + "/"
            + found.get().id().name());
        properties.put("encryption", named);
        return null;
    }

    /**
     * ARM's refusal of a disk write whose {@code diskEncryptionSetId} is not a string, or names a subscription it
     * cannot find, or null. ARM checks these before the Compute provider reads the body.
     */
    private Response setLinkRefused(ArmResourceId disk, Object encryption) {
        if (!(encryption instanceof Map<?, ?> sent) || sent.get(SET_ID) == null) {
            return null;
        }
        if (!(sent.get(SET_ID) instanceof String setId)) {
            return linkedIdType(VmDisks.TYPE + "/write", disk.id(), "properties.encryption." + SET_ID, sent.get(SET_ID));
        }
        return ArmResourceId.parse(setId).filter(parsed -> parsed.subscriptionId() != null)
            .map(parsed -> linkedSubscriptionRefused(directory, TYPE + "/read", disk, parsed)).orElse(null);
    }

    /** The id of the set a stored disk names, when it names one. */
    static Optional<ArmResourceId> setOf(Map<String, Object> disk) {
        return disk.get("properties") instanceof Map<?, ?> properties
                && properties.get("encryption") instanceof Map<?, ?> encryption
                && encryption.get(SET_ID) instanceof String id
            ? ArmResourceId.parse(id) : Optional.empty();
    }

    /** Whether two locations are the same region, as Azure compares them: without case or spaces. */
    static boolean sameLocation(String one, String other) {
        return other != null && one.replace(" ", "").equalsIgnoreCase(other.replace(" ", ""));
    }

    /** The {@code encryptionType} of a stored set. */
    private static String encryptionType(Map<String, Object> set) {
        return String.valueOf(ArmJson.cast(set.get(PROPERTIES)).get(ENCRYPTION_TYPE));
    }

    /** The {@code DiskEncryptionSetType} {@code sent} spells, matched ignoring case. */
    private static Optional<String> knownType(Object sent) {
        return sent instanceof String text
            ? ENCRYPTION_TYPES.stream().filter(text::equalsIgnoreCase).findFirst() : Optional.empty();
    }

    void clear() {
        sets.clear();
    }

    @Override
    public boolean indexEnabled() {
        return config.services().vm().enabled();
    }

    /** Sets joined the index after the default listings were pinned, so they show only in the full one. */
    @Override
    public boolean inDefaultListing() {
        return false;
    }

    @Override
    public List<Map<String, Object>> indexEntries(ArmScope scope) {
        return sets.list(scope).stream().map(stored -> {
            Map<String, Object> set = stored.value();
            return ArmResources.indexEntry(String.valueOf(set.get("id")), String.valueOf(set.get("name")), TYPE,
                String.valueOf(set.get("location")), tagsOf(set));
        }).toList();
    }

    static ArmResourceId setId(String sub, String rg, String name) {
        return ArmResourceId.parse(String.format("/subscriptions/%s/resourceGroups/%s/providers/%s/%s", sub, rg,
            TYPE, name)).orElseThrow();
    }

    /**
     * The refusal of a replacement of the set {@code stored}, or null: a location that is not the stored one, an
     * {@code encryptionType} that is not the stored one, and a key that is not the stored one while the identity sent
     * is {@code None}.
     */
    private static Response refusedChange(ArmResourceId id, Map<String, Object> stored, Map<String, Object> body,
                                          Map<String, Object> properties) {
        String location = String.valueOf(stored.get("location"));
        if (!location.equalsIgnoreCase(String.valueOf(body.get("location")))) {
            return ArmErrors.error(409, "InvalidResourceLocation", "The resource '" + stored.get("name")
                + "' already exists in location '" + location + "' in resource group '" + id.resourceGroup()
                + "'. A resource with the same name cannot be created in location '" + body.get("location")
                + "'. Please select a new resource name.");
        }
        Map<String, Object> was = ArmJson.cast(stored.get(PROPERTIES));
        Map<String, Object> sent = new LinkedHashMap<>(properties);
        sent.putIfAbsent(ENCRYPTION_TYPE, CUSTOMER_KEY);
        Response refused = typeChangeRefused(was, sent);
        if (refused != null) {
            return refused;
        }
        Object storedKey = ArmJson.cast(was.get(ACTIVE_KEY)).get(KEY_URL_MEMBER);
        Object sentKey = ArmJson.cast(properties.get(ACTIVE_KEY)).get(KEY_URL_MEMBER);
        if (ArmIdentities.NONE.equals(identityType(body)) && !String.valueOf(storedKey).equals(sentKey)) {
            return ArmErrors.error(409, "OperationNotAllowed",
                "DiskEncryptionSet cannot be updated to a different key when identity type is set to 'None'");
        }
        return null;
    }

    /** The 409 for an {@code encryptionType} sent that is not the stored one, or null. */
    private static Response typeChangeRefused(Map<String, Object> stored, Map<String, Object> sent) {
        Object type = sent.get(ENCRYPTION_TYPE);
        if (type != null && !String.valueOf(type).equalsIgnoreCase(String.valueOf(stored.get(ENCRYPTION_TYPE)))) {
            return error(409, "PropertyChangeNotAllowed",
                "Changing property '" + TARGET + ENCRYPTION_TYPE + "' is not allowed.", TARGET + ENCRYPTION_TYPE);
        }
        return null;
    }

    /**
     * The 400 for an {@code activeKey} Azure refuses, or null: one with no {@code keyUrl}, one whose {@code keyUrl}
     * is not a versioned key URL, and one whose {@code sourceVault} has no id, names no Key Vault, or is not the vault
     * the URL names. A vault in another resource group is accepted, as on Azure. Azure also
     * refuses a URL whose vault does not exist; the emulator does not reach the vault, so it does not.
     */
    private static Response keyRefused(Map<String, Object> activeKey) {
        Object url = activeKey.get(KEY_URL_MEMBER);
        String target = TARGET + ACTIVE_KEY + "." + KEY_URL_MEMBER;
        if (!(url instanceof String keyUrl) || keyUrl.isEmpty()) {
            return invalidParameter("Required parameter '" + target + "' is missing (null).", target);
        }
        Matcher matcher = KEY_URL.matcher(keyUrl);
        if (!matcher.matches()) {
            return invalidParameter(keyUrl + " is not a valid versioned Key Vault Key URL. It should be in the format "
                + "https://<vaultEndpoint>/keys/<keyName>/<keyVersion>.", target);
        }
        if (activeKey.get(SOURCE_VAULT) instanceof Map<?, ?> vault) {
            String vaultTarget = TARGET + ACTIVE_KEY + "." + SOURCE_VAULT + ".id";
            if (!(vault.get("id") instanceof String vaultId)) {
                return invalidParameter("Required parameter '" + vaultTarget + "' is missing (null).", vaultTarget);
            }
            Optional<ArmResourceId> parsed = ArmResourceId.parse(vaultId);
            if (parsed.isEmpty() || parsed.get().subscriptionId() == null) {
                return ArmErrors.error(400, "LinkedInvalidPropertyId", "Property id '" + vaultId + "' at path "
                    + "'properties.activeKey.sourceVault.id' is invalid. Expect fully qualified resource Id that "
                    + "start with '/subscriptions/{subscriptionId}' or '/providers/{resourceProviderNamespace}/'.");
            }
            String vaultName = parsed.get().name();
            boolean keyVault = "Microsoft.KeyVault/vaults".equalsIgnoreCase(parsed.get().typePath())
                || "Microsoft.KeyVault/managedHSMs".equalsIgnoreCase(parsed.get().typePath());
            if (!keyVault || vaultName == null) {
                return invalidParameter(vaultId + " is not a valid Key Vault resource Id. It should be in the format "
                    + KEY_VAULT_FORMAT + ".", vaultTarget);
            }
            if (!vaultName.equalsIgnoreCase(matcher.group(1))) {
                return ArmErrors.error(400, "BadRequest", "KeyVaultSecret: " + keyUrl + " must belong to KeyVault: "
                    + vaultName);
            }
        }
        return null;
    }

    /** The 400 for a {@code federatedClientId} that is neither {@code None} nor a client id, or null. */
    private static Response federatedClientRefused(Map<String, Object> properties) {
        Object client = properties.get("federatedClientId");
        if (client == null || "None".equals(client) || client instanceof String text && GUID.matcher(text).matches()) {
            return null;
        }
        return ArmErrors.error(400, "BadRequest", "Federated client id can only be set to either 'None' or client id "
            + "of the multi-tenant AAD application.");
    }

    /**
     * A 400 for a body ARM or the Compute provider cannot read: a member that must be an object sent as something
     * else, an identity type that is not one, a user-assigned identity naming none on a create (ARM's own check; a
     * PATCH gets {@link #identityOperationRefused}), and an {@code encryptionType}
     * that is not a {@code DiskEncryptionSetType}.
     */
    private static Response malformed(Map<String, Object> body, boolean create) {
        for (String member : List.of(PROPERTIES, "tags", IDENTITY)) {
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
        if (body.get(IDENTITY) instanceof Map<?, ?> identity) {
            Object type = identity.get("type");
            if (type != null && ArmIdentities.type(type).isEmpty()) {
                return invalidContent("The request content was invalid and could not be deserialized: 'Error "
                    + "converting value \"" + type + "\" to type 'Microsoft.WindowsAzure.Governance.PolicyService."
                    + "Models.Policy.ResourceIdentityType'. Path 'identity.type'.'.");
            }
            if (create && namesNoUserIdentity(ArmJson.cast(identity))) {
                return ArmErrors.error(400, "MissingIdentityIds",
                    "The identity ids must not be null or empty for 'UserAssigned' identity type.");
            }
        }
        if (body.get(PROPERTIES) instanceof Map<?, ?> properties) {
            Object type = properties.get(ENCRYPTION_TYPE);
            if (type != null && knownType(type).isEmpty()) {
                return error(400, "BadRequest", "Error converting value \"" + type + "\" to type 'System.Nullable`1"
                    + "[Microsoft.WindowsAzure.DiskRP.DiskService.API.EncryptionType]'. Path 'properties."
                    + ENCRYPTION_TYPE + "'.", "apiDiskEncryptionSet.properties." + ENCRYPTION_TYPE);
            }
            if (properties.get(ACTIVE_KEY) != null && !(properties.get(ACTIVE_KEY) instanceof Map<?, ?>)) {
                return invalidContent("The property '" + ACTIVE_KEY + "' must be an object.");
            }
            Object vault = properties.get(ACTIVE_KEY) instanceof Map<?, ?> key ? key.get(SOURCE_VAULT) : null;
            if (vault != null && !(vault instanceof Map<?, ?>)) {
                return error(400, "BadRequest", "Error converting value " + jsonValue(vault) + " to type "
                    + "'Microsoft.WindowsAzure.DiskRP.DiskService.API.SourceVault'. Path 'properties." + ACTIVE_KEY + "."
                    + SOURCE_VAULT + "'.", "apiDiskEncryptionSet.properties." + ACTIVE_KEY + "." + SOURCE_VAULT);
            }
            Object rotation = properties.get(ROTATION);
            if (rotation != null && rotation(rotation).isEmpty()) {
                return rotation instanceof String text
                    ? error(400, "BadRequest", "Could not convert string to boolean: " + text + ". Path 'properties."
                        + ROTATION + "'.", "apiDiskEncryptionSet.properties." + ROTATION)
                    : ArmErrors.error(400, "BadRequest", "The request message is invalid.");
            }
        }
        return null;
    }

    /**
     * A {@code rotationToLatestKeyVersionEnabled} as the boolean Azure reads it, or empty when it cannot: Azure reads
     * {@code "true"} and {@code "false"} in any case, and a number as true unless it is zero.
     */
    private static Optional<Boolean> rotation(Object value) {
        return switch (value) {
            case Boolean flag -> Optional.of(flag);
            case String text when "true".equalsIgnoreCase(text) || "false".equalsIgnoreCase(text) ->
                Optional.of(Boolean.parseBoolean(text));
            case Number number -> Optional.of(number.doubleValue() != 0);
            default -> Optional.empty();
        };
    }

    /** Replaces a sent {@code rotationToLatestKeyVersionEnabled} with the boolean Azure answers for it. */
    private static void coerceRotation(Map<String, Object> properties) {
        if (properties.get(ROTATION) != null) {
            properties.put(ROTATION, rotation(properties.get(ROTATION)).orElseThrow());
        }
    }

    /**
     * ARM's refusal of a set write whose {@code sourceVault.id} is not a string, or names a subscription it cannot
     * find, or null. ARM checks these before the Compute provider reads the body.
     */
    private Response vaultLinkRefused(ArmResourceId id, Map<String, Object> body) {
        if (!(body.get(PROPERTIES) instanceof Map<?, ?> properties)
                || !(properties.get(ACTIVE_KEY) instanceof Map<?, ?> key)
                || !(key.get(SOURCE_VAULT) instanceof Map<?, ?> vault) || vault.get("id") == null) {
            return null;
        }
        if (!(vault.get("id") instanceof String vaultId)) {
            return linkedIdType(TYPE + "/write", id.id(), "properties.activeKey.sourceVault.id", vault.get("id"));
        }
        return ArmResourceId.parse(vaultId).filter(parsed -> parsed.subscriptionId() != null)
            .map(parsed -> linkedSubscriptionRefused(directory, "Microsoft.KeyVault/vaults/deploy/action", id,
                parsed))
            .orElse(null);
    }

    /** ARM's 400 for a linked resource id sent as something other than a string. */
    static Response linkedIdType(String action, String scope, String path, Object value) {
        return ArmErrors.error(400, "LinkedAuthorizationFailed", "The client has permission to perform action '"
            + action + "' on scope '" + scope + "'; however, the linked  property '" + path + "' has values which are "
            + "of invalid types '" + jsonType(value) + "'. The values can only be of type 'String' or Null.");
    }

    /** ARM's 403 for a linked resource in a subscription other than the request's that it cannot find, or null. */
    static Response linkedSubscriptionRefused(AzureDirectory directory, String action, ArmResourceId scope,
                                              ArmResourceId linked) {
        if (linked.subscriptionId().equalsIgnoreCase(scope.subscriptionId())
                || directory.subscription(linked.subscriptionId()).isPresent()) {
            return null;
        }
        return ArmErrors.error(403, "LinkedAuthorizationFailed", "The client has permission to perform action '"
            + action + "' on scope '" + scope.id() + "', however the linked subscription '" + linked.subscriptionId()
            + "' was not found. ");
    }

    /** The JSON type ARM names for a value, as Json.NET calls it. */
    private static String jsonType(Object value) {
        return switch (value) {
            case Map<?, ?> object -> "Object";
            case List<?> array -> "Array";
            case Boolean flag -> "Boolean";
            case Double number -> "Float";
            case Float number -> "Float";
            default -> "Integer";
        };
    }

    /** A value as Json.NET quotes it in a conversion error: a string in quotes, anything else as it is. */
    private static String jsonValue(Object value) {
        return value instanceof String text ? "\"" + text + "\"" : String.valueOf(value);
    }

    /** The identity type a body sends, in the spec's spelling; {@code None} when it sends none. */
    private static String identityType(Map<String, Object> body) {
        return ArmIdentities.type(ArmJson.cast(body.get(IDENTITY)).get("type")).orElse(ArmIdentities.NONE);
    }

    /**
     * The stored set: the sent members with the read-only ones dropped, the {@code encryptionType} in the spec's
     * spelling and defaulted, and the identity resolved over the replaced set's, so its principal stays.
     */
    private Map<String, Object> document(ArmResourceId id, String location, Map<String, Object> body,
                                         Map<String, Object> sent, Map<String, Object> previous, AzureRequest req) {
        Map<String, Object> properties = new LinkedHashMap<>(sent);
        READ_ONLY.forEach(properties::remove);
        coerceRotation(properties);
        properties.put(ACTIVE_KEY, activeKey(ArmJson.cast(sent.get(ACTIVE_KEY))));
        properties.put(ENCRYPTION_TYPE, knownType(sent.get(ENCRYPTION_TYPE)).orElse(CUSTOMER_KEY));

        Map<String, Object> set = new LinkedHashMap<>();
        set.put("id", previous != null ? previous.get("id") : id.id());
        set.put("name", previous != null ? previous.get("name") : id.name());
        set.put("type", TYPE);
        set.put("location", location);
        if (body.get("tags") != null) {
            set.put("tags", body.get("tags"));
        }
        Map<String, Object> identity = identities.resolve(body.get(IDENTITY),
            previous != null ? ArmJson.cast(previous.get(IDENTITY)) : null, req.scope());
        if (identity != null) {
            set.put(IDENTITY, identity);
        }
        set.put(PROPERTIES, properties);
        return ordered(set);
    }

    /**
     * The members of an {@code activeKey} in the order Azure answers them: {@code sourceVault}, then the URL. A member
     * sent as null is not answered, as Azure was seen to treat {@code sourceVault}.
     */
    private static Map<String, Object> activeKey(Map<String, Object> sent) {
        Map<String, Object> key = new LinkedHashMap<>();
        if (sent.get(SOURCE_VAULT) != null) {
            key.put(SOURCE_VAULT, sent.get(SOURCE_VAULT));
        }
        sent.forEach((member, value) -> {
            if (value != null) {
                key.putIfAbsent(member, value);
            }
        });
        return key;
    }

    /**
     * A set's members in the order Azure answers them, and its properties with {@code encryptionType} after the key,
     * so a write that sends them in another order is answered the same.
     */
    private static Map<String, Object> ordered(Map<String, Object> set) {
        Map<String, Object> ordered = new LinkedHashMap<>();
        for (String member : List.of("id", "name", "type", "location", "tags", IDENTITY)) {
            if (set.get(member) != null) {
                ordered.put(member, set.get(member));
            }
        }
        Map<String, Object> properties = new LinkedHashMap<>();
        Map<String, Object> was = ArmJson.cast(set.get(PROPERTIES));
        properties.put(ACTIVE_KEY, was.get(ACTIVE_KEY));
        properties.put(ENCRYPTION_TYPE, was.get(ENCRYPTION_TYPE));
        was.forEach(properties::putIfAbsent);
        ordered.put(PROPERTIES, properties);
        set.forEach(ordered::putIfAbsent);
        return ordered;
    }

    /** A stored set as ARM answers it: {@code name} first, and {@code provisioningState} {@code Succeeded}. */
    private static Map<String, Object> view(Map<String, Object> stored) {
        Map<String, Object> set = new LinkedHashMap<>();
        set.put("name", stored.get("name"));
        stored.forEach(set::putIfAbsent);
        Map<String, Object> properties = new LinkedHashMap<>(ArmJson.cast(stored.get(PROPERTIES)));
        properties.put("provisioningState", "Succeeded");
        set.put(PROPERTIES, properties);
        return set;
    }

    /** The 409 for a delete of a set a disk names, which Azure answers naming the first. */
    private static Response inUse(Map<String, Object> set, List<String> disks) {
        String disk = ArmResourceId.parse(disks.getFirst()).map(ArmResourceId::name).orElse(disks.getFirst());
        return ArmErrors.error(409, "OperationNotAllowed", "DiskEncryptionSet '" + set.get("name")
            + "' is being used by resource '" + disk + "' and cannot be deleted.");
    }

    /**
     * A disk's id as {@code associatedResources} answers it: Azure answers its resource group and its name in capitals,
     * whatever case they were created in.
     */
    private static String associatedId(String diskId) {
        return ArmResourceId.parse(diskId).map(parsed -> "/subscriptions/" + parsed.subscriptionId()
            + "/resourceGroups/" + parsed.resourceGroup().toUpperCase(Locale.ROOT) + "/providers/" + VmDisks.TYPE + "/"
            + parsed.name().toUpperCase(Locale.ROOT)).orElse(diskId);
    }

    private static Map<String, String> tagsOf(Map<String, Object> set) {
        if (!(set.get("tags") instanceof Map<?, ?> tags)) {
            return null;
        }
        Map<String, String> strings = new LinkedHashMap<>();
        tags.forEach((key, value) -> strings.put(String.valueOf(key), String.valueOf(value)));
        return strings;
    }

    private static Response ok(Map<String, Object> body) {
        return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
    }

    /** ARM's 404 for a set that does not exist. */
    private static Response notFound(ArmResourceId id) {
        return ArmErrors.notFound("The Resource '" + TYPE + "/" + id.name() + "' under resource group '"
            + id.resourceGroup() + "' was not found. For more details please go to "
            + "https://aka.ms/ARMResourceNotFoundFix");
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
