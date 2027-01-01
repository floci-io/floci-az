package io.floci.az.services.storageaccounts;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureErrorResponse;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.arm.ArmErrors;
import io.floci.az.core.arm.ArmJson;
import io.floci.az.core.arm.ArmPaths;
import io.floci.az.core.arm.ArmProviderService;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.ArmResourceStore;
import io.floci.az.core.arm.ArmResourceStore.Stored;
import io.floci.az.core.arm.ArmScope;
import io.floci.az.core.arm.GlobalNameRegistry;
import io.floci.az.core.arm.GlobalNameSource;
import io.floci.az.core.arm.StoreIndexSource;
import io.floci.az.core.auth.StorageAccountGate;
import io.floci.az.core.auth.StorageAccountKeys;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudDefaults;
import io.floci.az.core.cloud.CloudProfile;
import io.floci.az.core.cloud.CloudSuffix;
import io.floci.az.services.blob.BlobDeleteRetention;
import io.floci.az.services.blob.BlobLeaseService;
import io.floci.az.services.blob.BlobServiceHandler;
import io.floci.az.services.queue.QueueServiceHandler;
import io.floci.az.services.table.TableServiceHandler;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageFactory;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;


/**
 * Microsoft.Storage's management plane: storage accounts, ARM shells over the Blob, Queue and Table data planes, which
 * know an account by its name alone. Their containers and queues are answered from those data planes, and
 * {@code blobServices/default} and {@code queueServices/default} are synthesized. Reached through {@code ArmHandler}'s
 * provider lane, inside the ARM request gate, which checks the account name and owns it ({@link StorageArmSurface})
 * before a PUT gets here.
 *
 * <p>Accounts are one {@link ArmResourceStore} of the ARM documents responses return, over the {@value #STORE}
 * backend, keyed by canonical id, so a path that differs only in case addresses the one account and the casing of its
 * first PUT is what responses echo. The store follows the global storage mode. Accounts were kept in memory before, so
 * there are no older entries to read.
 *
 * <p>The package sits beside {@code blob} and {@code queue} rather than inside either: an account spans both data
 * planes (and Table's), so neither owns it.
 */
@ApplicationScoped
public class StorageAccountArmService
        implements ArmProviderService, StoreIndexSource, GlobalNameSource, Resettable {

    private static final Logger LOG = Logger.getLogger(StorageAccountArmService.class);

    /** The {@link StorageFactory} backend accounts live in. */
    static final String STORE = "arm-storage";

    private static final String NAMESPACE = "Microsoft.Storage";
    private static final String ACCOUNT_TYPE = NAMESPACE + "/storageAccounts";
    private static final String MANAGEMENT_POLICY_TYPE = ACCOUNT_TYPE + "/managementPolicies";
    private static final String ACCOUNT_MIGRATION_TYPE = ACCOUNT_TYPE + "/accountMigrations";
    private static final String BLOB_SERVICE_TYPE = ACCOUNT_TYPE + "/blobServices";
    /** What {@code StorageAccountProperties} marks readOnly and the create parameters do not accept. */
    private static final Set<String> READ_ONLY_PROPERTIES = Set.of(
            "provisioningState", "primaryEndpoints", "primaryLocation", "statusOfPrimary", "lastGeoFailoverTime",
            "secondaryLocation", "statusOfSecondary", "creationTime", "keyCreationTime", "secondaryEndpoints",
            "geoReplicationStats", "failoverInProgress", "privateEndpointConnections", "blobRestoreStatus",
            "isSkuConversionBlocked", "accountMigrationInProgress", "storageAccountSkuConversionStatus");

    /**
     * The properties {@code StorageAccountPropertiesUpdateParameters} declares at 2025-08-01, the version azurerm pins:
     * the ones a {@code StorageAccounts_Update} PATCH may change. Anything else in its {@code properties} is ignored.
     */
    private static final Set<String> UPDATABLE_PROPERTIES = Set.of(
            "accessTier", "allowBlobPublicAccess", "allowCrossTenantReplication", "allowSharedKeyAccess",
            "allowSharedKeyAccessForServices", "allowedCopyScope", "azureFilesIdentityBasedAuthentication",
            "customDomain", "dataCollaborationPolicyProperties", "defaultToOAuthAuthentication", "dnsEndpointType",
            "dualStackEndpointPreference", "enableExtendedGroups", "encryption", "geoPriorityReplicationStatus",
            "immutableStorageWithVersioning", "isLocalUserEnabled", "isSftpEnabled", "keyPolicy",
            "largeFileSharesState", "minimumTlsVersion", "networkAcls", "publicNetworkAccess", "routingPreference",
            "sasPolicy", "supportsHttpsTrafficOnly");

    /**
     * A resource group's account collection, query stripped. The namespace matches in any casing, as clients
     * disagree on it; the type and child segments in the casing {@link ArmPaths#resourceName} reads the account
     * name with.
     */
    private static final String RG_ACCOUNTS_PATH =
        "subscriptions/[^/]+/(?i:resourceGroups)/[^/]+/providers/(?i:Microsoft\\.Storage)/storageAccounts";
    private static final Pattern RG_ACCOUNTS = Pattern.compile(RG_ACCOUNTS_PATH);
    private static final Pattern ACCOUNT = Pattern.compile(RG_ACCOUNTS_PATH + "/[^/]+");

    /** The account sub-paths this service serves; every other one is a 404. */
    private enum Child {
        LIST_KEYS("listKeys"),
        REGENERATE_KEY("regenerateKey"),
        MANAGEMENT_POLICY("managementPolicies/default"),
        BLOB_SERVICE("blobServices/default"),
        BLOB_CONTAINERS("blobServices/default/containers"),
        BLOB_CONTAINER("blobServices/default/containers/[^/]+"),
        QUEUE_SERVICE("queueServices/default"),
        QUEUE("queueServices/default/queues/[^/]+"),
        FILE_SERVICE("fileServices/default"),
        ACCOUNT_MIGRATION("accountMigrations/default");

        private final Pattern pattern;

        Child(String suffix) {
            this.pattern = Pattern.compile(RG_ACCOUNTS_PATH + "/[^/]+/" + suffix);
        }
    }

    private final ArmResourceStore<Map<String, Object>> accounts;
    /** Each account's {@code managementPolicies/default}, in the accounts' backend. */
    private final ArmResourceStore<Map<String, Object>> managementPolicies;
    /** Each account's {@code blobServices/default} as last set, in the accounts' backend. */
    private final ArmResourceStore<Map<String, Object>> blobServices;
    private final GlobalNameRegistry names;
    private final EmulatorConfig config;
    private final BlobServiceHandler blobHandler;
    private final QueueServiceHandler queueHandler;
    private final TableServiceHandler tableHandler;

    private final CloudDefaults defaults;
    private final StorageAccountKeys keys;
    private final StorageAccountGate gate;

    @Inject
    public StorageAccountArmService(StorageFactory storageFactory, GlobalNameRegistry names, EmulatorConfig config,
                                    BlobServiceHandler blobHandler, QueueServiceHandler queueHandler,
                                    TableServiceHandler tableHandler, CloudDefaults defaults, StorageAccountKeys keys,
                                    StorageAccountGate gate) {
        this.defaults = defaults;
        this.keys = keys;
        this.gate = gate;
        // Typed, so the account's child documents can share the backend: accounts were only ever written under
        // canonical account ids, which the typed store still owns.
        this.accounts = ArmResourceStore.create(storageFactory, STORE, ACCOUNT_TYPE, documentType(),
            StorageAccountArmService::idOf, key -> false);
        this.managementPolicies = ArmResourceStore.create(storageFactory, STORE, MANAGEMENT_POLICY_TYPE,
            documentType(), StorageAccountArmService::idOf, key -> false);
        this.blobServices = ArmResourceStore.create(storageFactory, STORE, BLOB_SERVICE_TYPE, documentType(),
            StorageAccountArmService::idOf, key -> false);
        this.names = names;
        this.config = config;
        this.blobHandler = blobHandler;
        this.queueHandler = queueHandler;
        this.tableHandler = tableHandler;
    }

    @SuppressWarnings("unchecked")
    private static Class<Map<String, Object>> documentType() {
        return (Class<Map<String, Object>>) (Class<?>) Map.class;
    }

    private static String idOf(Map<String, Object> document) {
        return String.valueOf(document.get("id"));
    }

    /**
     * Restore data-plane account settings from persisted ARM accounts. An account that still has its record is opened
     * for writes too: the gate and the record are in different stores, so a crash between their two writes can leave
     * a live account closed. One whose delete failed partway opens as well, and a retried delete closes it again and
     * sweeps whatever was written in between.
     */
    void restoreHierarchicalNamespaces(@Observes StartupEvent event) {
        for (Stored<Map<String, Object>> stored : accounts.all()) {
            Map<String, Object> properties = ArmJson.cast(stored.value().get("properties"));
            blobHandler.setHierarchicalNamespaceEnabled(stored.id().name(),
                Boolean.TRUE.equals(properties.get("isHnsEnabled")));
            syncAccountSettings(stored.id().name(), properties);
            blobServices.get(blobServiceId(stored.id()))
                    .ifPresent(service -> restoreBlobService(stored.id(), service.value()));
            gate.reopen(String.valueOf(stored.value().get("name")));
        }
    }

    private void restoreBlobService(ArmResourceId accountId, Map<String, Object> blobService) {
        blobHandler.setVersioningEnabled(accountId.name(), versioning(accountId, blobService));
        try {
            blobHandler.restoreDeleteRetention(accountId.name(),
                    deleteRetention(ArmJson.cast(blobService.get("properties"))));
        } catch (IllegalArgumentException e) {
            LOG.warnv("Storage account {0} has an invalid persisted deleteRetentionPolicy; deletes are permanent: {1}",
                    accountId.name(), e.getMessage());
        }
    }

    /**
     * The {@code deleteRetentionPolicy} of a blob service, or null when it is off or left out.
     *
     * @throws IllegalArgumentException when it is not a policy, or it is on and {@code days} is not a whole number in
     *                                  its range
     */
    private static BlobDeleteRetention deleteRetention(Map<String, Object> properties) {
        Object requested = properties.get("deleteRetentionPolicy");
        if (requested != null && !(requested instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("deleteRetentionPolicy must be an object.");
        }
        Map<String, Object> policy = ArmJson.cast(requested);
        boolean enabled = flag(policy, "enabled");
        boolean allowPermanentDelete = flag(policy, "allowPermanentDelete");
        Object sent = policy.get("days");
        if (sent != null && !(sent instanceof Number)) {
            throw new IllegalArgumentException("The days of the delete retention policy must be a number.");
        }
        if (!enabled) {
            return null;
        }
        int days = sent instanceof Number number && number.doubleValue() == number.intValue() ? number.intValue() : 0;
        return new BlobDeleteRetention(true, days, allowPermanentDelete);
    }

    private static boolean flag(Map<String, Object> policy, String name) {
        Object value = policy.get(name);
        if (value != null && !(value instanceof Boolean)) {
            throw new IllegalArgumentException(name + " of the delete retention policy must be true or false.");
        }
        return Boolean.TRUE.equals(value);
    }

    private static ArmResourceId blobServiceId(ArmResourceId accountId) {
        return childId(accountId.id() + "/blobServices/default");
    }

    /**
     * Whether the account makes blob versions. "Storage accounts with a hierarchical namespace enabled for use
     * with Azure Data Lake Storage aren't currently supported"
     * (<a href="https://learn.microsoft.com/en-us/azure/storage/blobs/versioning-overview">Microsoft Learn</a>), so
     * on such an account the property is kept and makes no versions.
     */
    private boolean versioning(ArmResourceId accountId, Map<String, Object> blobService) {
        Map<String, Object> properties = ArmJson.cast(blobService.get("properties"));
        boolean hierarchical = accounts.get(accountId)
                .map(account -> ArmJson.cast(account.value().get("properties")))
                .filter(account -> Boolean.TRUE.equals(account.get("isHnsEnabled"))).isPresent();
        return Boolean.TRUE.equals(properties.get("isVersioningEnabled")) && !hierarchical;
    }

    @Override
    public Set<String> providerNamespaces() {
        return Set.of(NAMESPACE);
    }

    @Override
    public boolean servesSubscriptionPaths() {
        return true;
    }

    @Override
    public Response handleArm(AzureRequest req, String path, String method, String sub) {
        // The resource group the routing filter resolved; none for a subscription-level path.
        Optional<String> rg = req.resourceGroup();
        return rg.isPresent()
            ? handleResourceGroupPath(req, path, method, sub, rg.get())
            : handleSubscriptionPath(req, path, sub);
    }

    // ── Subscription level ──────────────────────────────────────────────────

    private Response handleSubscriptionPath(AzureRequest req, String path, String sub) {
        // azurerm lists every account of the subscription during refresh and destroy.
        if (path.matches("subscriptions/[^/?]+/providers/(?i:Microsoft\\.Storage)/storageAccounts([?].*)?")) {
            return list(new ArmScope(sub, null));
        }
        // ARM paths are case-insensitive, and clients disagree on the casing of provider actions.
        if (path.toLowerCase(Locale.ROOT)
                .matches("subscriptions/[^/]+/providers/microsoft\\.storage/checknameavailability([?].*)?")) {
            return checkNameAvailability(req);
        }
        return armNotFound(path);
    }

    /**
     * {@code StorageAccounts_CheckNameAvailability}: a name outside the account name rule is {@code AccountNameInvalid},
     * an owned one {@code AlreadyExists}, answered from the name registry.
     */
    private Response checkNameAvailability(AzureRequest req) {
        String name = ArmJson.string(ArmJson.parseBodyLenient(req), "name", "");
        if (!StorageArmSurface.ACCOUNT_NAME.accepts(name)) {
            return Response.ok(Map.of(
                    "nameAvailable", false,
                    "reason", "AccountNameInvalid",
                    "message", StorageArmSurface.ACCOUNT_NAME.message(name))).build();
        }
        if (names.owner(cloud(req), CloudSuffix.BLOB, name).isEmpty()) {
            return Response.ok(Map.of("nameAvailable", true)).build();
        }
        return Response.ok(Map.of("nameAvailable", false, "reason", "AlreadyExists",
                "message", String.format(StorageArmSurface.ACCOUNT_DNS_NAME.conflictMessage(), name))).build();
    }

    // ── Resource group level ────────────────────────────────────────────────

    private Response handleResourceGroupPath(AzureRequest req, String path, String method, String sub, String rg) {
        String bare = withoutQuery(path);
        // GET .../storageAccounts  (list in RG)
        if (RG_ACCOUNTS.matcher(bare).matches()) {
            return list(new ArmScope(sub, rg));
        }
        // PUT/PATCH/GET/DELETE .../storageAccounts/{name}: the one path that writes an account, and the one the
        // gate's name rules check.
        if (ACCOUNT.matcher(bare).matches()) {
            return handleAccount(req, method, accountId(sub, rg, accountName(path)));
        }
        Child child = child(bare);
        if (child == null) {
            // A child type this service does not serve. Never an account write: the gate checks names on the
            // exact account path only, so treating it as one would create an account no name rule saw.
            return armNotFound(path);
        }

        // Containers, queues and keys reach the shared data plane, which knows only the account name.
        // Under a scope that does not own the account they must stop here, before touching the owner's data.
        // Lowercase, as every account's name is: ARM ids are case-insensitive, the data plane's keys are not.
        String account = accountName(path).toLowerCase(Locale.ROOT);
        // Taken before the ownership check: an account deleted and recreated elsewhere after it is not this one.
        StorageAccountGate.Admission admission = gate.admit(account);
        if (ownedByAnother(req, accountId(sub, rg, account))) {
            return armNotFound("storageAccounts/" + account);
        }
        return switch (child) {
            case LIST_KEYS -> listKeys(accountId(sub, rg, account), account);
            case REGENERATE_KEY -> regenerateKey(req, accountId(sub, rg, account), account);
            case MANAGEMENT_POLICY -> handleManagementPolicy(req, path, method, accountId(sub, rg, account));
            case BLOB_CONTAINERS -> listBlobContainers(withoutQuery(path), method, account);
            case BLOB_CONTAINER -> handleBlobContainer(req, path, method, admission);
            case QUEUE -> handleQueueResource(path, method, admission);
            case BLOB_SERVICE -> handleBlobService(req, path, method, accountId(sub, rg, account));
            case QUEUE_SERVICE -> serviceProperties(path, "queueServices");
            case FILE_SERVICE -> serviceProperties(path, "fileServices");
            case ACCOUNT_MIGRATION -> accountMigration(path, method, accountId(sub, rg, account));
        };
    }

    private Response handleAccount(AzureRequest req, String method, ArmResourceId id) {
        return switch (method) {
            case "PUT"    -> createOrUpdate(req, id);
            case "PATCH"  -> update(req, id);
            case "GET"    -> accounts.get(id)
                    .map(stored -> Response.ok(served(stored.value())).build())
                    .orElseGet(() -> armNotFound("storageAccounts/" + id.name()));
            case "DELETE" -> delete(id);
            default       -> Response.status(405).build();
        };
    }

    /** The served child an account sub-path addresses, or null for any other child path. */
    private static Child child(String bare) {
        for (Child child : Child.values()) {
            if (child.pattern.matcher(bare).matches()) {
                return child;
            }
        }
        return null;
    }

    // ── Management policy and blob service properties ───────────────────────

    /**
     * {@code ManagementPolicies_CreateOrUpdate}, {@code _Get} and {@code _Delete} (2025-08-01): the account's one
     * lifecycle policy, named {@code default}. The PUT keeps {@code properties.policy} as sent and answers 200, the
     * only status the spec declares; the GET answers 404 until a policy is set; the DELETE answers 200 when it removed
     * one and 204 when there was none, both of which the spec declares. Synchronized with {@link #delete}, so a write
     * cannot land between an account's delete and the removal of its policy.
     */
    private synchronized Response handleManagementPolicy(AzureRequest req, String path, String method,
                                                         ArmResourceId accountId) {
        ArmResourceId id = childId(path);
        return switch (method) {
            case "PUT" -> {
                if (accounts.get(accountId).isEmpty()) {
                    yield armNotFound("storageAccounts/" + accountId.name());
                }
                // A malformed body throws, which ArmHandler answers as 400 InvalidRequestContent.
                Object policy = ArmJson.cast(ArmJson.parseBodyStrict(req).get("properties")).get("policy");
                if (!(policy instanceof Map<?, ?>)) {
                    // ManagementPolicyProperties requires policy (2025-08-01).
                    yield invalidContent("properties.policy is required and must be an object.");
                }
                Map<String, Object> properties = new LinkedHashMap<>();
                properties.put("lastModifiedTime", Instant.now().toString());
                properties.put("policy", ArmJson.cast(policy));
                Map<String, Object> written = managementPolicies.createOrUpdate(id,
                        ignored -> childDocument(id.id(), MANAGEMENT_POLICY_TYPE, properties)).stored().value();
                yield Response.ok(written).build();
            }
            case "GET" -> managementPolicies.get(id)
                    .map(stored -> Response.ok(stored.value()).build())
                    .orElseGet(() -> armNotFound("storageAccounts/" + accountId.name() + "/managementPolicies/default"));
            case "DELETE" -> Response.status(managementPolicies.delete(id).isPresent() ? 200 : 204).build();
            default -> Response.status(405).build();
        };
    }

    /**
     * {@code BlobServices_SetServiceProperties} and {@code _GetServiceProperties} (2025-08-01), both 200. The PUT's
     * {@code properties} replace the ones set before, as a PUT does; azurerm always sends the whole set. Until one is
     * set the GET answers the synthesized empty service, which azurerm reads back for every account. Synchronized
     * with {@link #delete} like the policy.
     */
    private synchronized Response handleBlobService(AzureRequest req, String path, String method,
                                                    ArmResourceId accountId) {
        ArmResourceId id = childId(path);
        return switch (method) {
            case "PUT" -> {
                if (accounts.get(accountId).isEmpty()) {
                    yield armNotFound("storageAccounts/" + accountId.name());
                }
                Object requested = ArmJson.parseBodyStrict(req).get("properties");
                if (requested != null && !(requested instanceof Map<?, ?>)) {
                    yield invalidContent("properties must be an object.");
                }
                Map<String, Object> properties = new LinkedHashMap<>(ArmJson.cast(requested));
                Object versioning = properties.get("isVersioningEnabled");
                if (versioning != null && !(versioning instanceof Boolean)) {
                    yield invalidContent("isVersioningEnabled must be true or false.");
                }
                BlobDeleteRetention retention;
                try {
                    retention = deleteRetention(properties);
                } catch (IllegalArgumentException e) {
                    yield ArmErrors.error(400, "InvalidValuesForRequestParameters", e.getMessage());
                }
                Map<String, Object> written = blobServices.createOrUpdate(id,
                        ignored -> childDocument(id.id(), BLOB_SERVICE_TYPE, properties)).stored().value();
                blobHandler.setBlobService(accountId.name(), versioning(accountId, written), retention);
                yield Response.ok(written).build();
            }
            case "GET" -> blobServices.get(id)
                    .map(stored -> Response.ok(stored.value()).build())
                    .orElseGet(() -> serviceProperties(path, "blobServices"));
            default -> Response.status(405).build();
        };
    }

    /** A body that parsed but has the wrong shape: refused before either store changes. */
    /**
     * {@code StorageAccounts_GetCustomerInitiatedMigration} (2025-08-01): GET only, 200 the one declared status.
     * azurerm 5.4 and later read it on every create, update and refresh of a storage account and fail on anything
     * else, so an account that never migrated answers 200 too: its current SKU as {@code targetSkuName} and no
     * {@code migrationStatus}, which azurerm reads as no migration in progress. Customer-initiated migrations are not
     * emulated, so there is nothing to store.
     */
    private Response accountMigration(String path, String method, ArmResourceId accountId) {
        if (!"GET".equals(method)) {
            return Response.status(405).build();
        }
        return accounts.get(accountId)
                .map(stored -> {
                    Map<String, Object> sku = ArmJson.cast(stored.value().get("sku"));
                    Map<String, Object> properties = new LinkedHashMap<>();
                    properties.put("targetSkuName", ArmJson.string(sku, "name", "Standard_LRS"));
                    return Response.ok(childDocument(childId(path).id(), ACCOUNT_MIGRATION_TYPE, properties)).build();
                })
                .orElseGet(() -> armNotFound("storageAccounts/" + accountId.name()));
    }

    private static Response invalidContent(String detail) {
        return ArmErrors.error(400, "InvalidRequestContent",
                "The request content was invalid and could not be deserialized: " + detail);
    }

    private static ArmResourceId childId(String path) {
        return ArmResourceId.parse("/" + withoutQuery(path).replaceFirst("^/+", "")).orElseThrow();
    }

    private static Map<String, Object> childDocument(String id, String type, Map<String, Object> properties) {
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("id", id);
        document.put("name", "default");
        document.put("type", type);
        document.put("properties", properties);
        return document;
    }

    /**
     * The synthesized {@code default} service of an account: {@code blobServices} until its properties are set,
     * {@code queueServices}, and {@code fileServices}, which azurerm reads back for every StorageV2 account.
     */
    private static Response serviceProperties(String path, String service) {
        return Response.ok(Map.of("id", withoutQuery(path), "name", "default",
                "type", ACCOUNT_TYPE + "/" + service,
                "properties", Map.of())).build();
    }

    private static String withoutQuery(String path) {
        int q = path.indexOf('?');
        return q < 0 ? path : path.substring(0, q);
    }

    /** Whether the account's name belongs to a resource other than {@code id}, in another scope. */
    private boolean ownedByAnother(AzureRequest req, ArmResourceId id) {
        return names.owner(cloud(req), CloudSuffix.BLOB, id.name())
                .filter(owner -> !owner.canonicalKey().equals(id.canonicalKey()))
                .isPresent();
    }

    private static ArmResourceId accountId(String sub, String rg, String account) {
        String id = "/subscriptions/" + sub + "/resourceGroups/" + rg + "/providers/" + ACCOUNT_TYPE + "/" + account;
        return ArmResourceId.parse(id).orElseThrow();
    }

    private static String accountName(String path) {
        return ArmPaths.resourceName(path, "storageAccounts", "unknown");
    }

    private Response list(ArmScope scope) {
        return Response.ok(Map.of("value", documents(scope))).build();
    }

    /**
     * The accounts in {@code scope}, ordered by canonical id: a stable order whatever the backend's key order, which
     * for the memory backend is a hash order.
     */
    private List<Map<String, Object>> documents(ArmScope scope) {
        return accounts.list(scope).stream()
                .sorted(Comparator.comparing(stored -> stored.id().canonicalKey()))
                .map(stored -> served(stored.value()))
                .toList();
    }

    /**
     * {@code StorageAccounts_Create}. The gate has checked the name and reserved it before this runs, so a name
     * another account owns never gets here. A re-PUT keeps the id and name the account was created with, and
     * refuses to change {@code isHnsEnabled}. Synchronized so the check and the write are one step. The data plane
     * takes writes for the name again once the record is stored, so a refused PUT leaves a deleted name closed.
     */
    private synchronized Response createOrUpdate(AzureRequest req, ArmResourceId id) {
        Map<String, Object> body = ArmJson.parseBodyLenient(req);
        Map<String, Object> requestedProperties = ArmJson.cast(body.get("properties"));
        if (!validAccessTier(requestedProperties.get("accessTier"))) {
            return ArmErrors.error(400, "InvalidValuesForRequestParameters", "Invalid storage account access tier.");
        }
        Optional<Map<String, Object>> existing = accounts.get(id).map(Stored::value);
        Map<String, Object> existingProperties = ArmJson.cast(existing.map(e -> e.get("properties")).orElse(null));
        boolean existingHnsEnabled = Boolean.TRUE.equals(existingProperties.get("isHnsEnabled"));
        if (existing.isPresent() && requestedProperties.containsKey("isHnsEnabled")
                && existingHnsEnabled != Boolean.TRUE.equals(requestedProperties.get("isHnsEnabled"))) {
            return ArmErrors.error(400, "AccountPropertyCannotBeUpdated",
                    "The property 'isHnsEnabled' was specified in the input, but it cannot be updated as it is "
                            + "read-only. For more information, see - https://aka.ms/storageaccountupdate");
        }
        String account = existing.map(e -> String.valueOf(e.get("name"))).orElse(id.name());
        boolean hnsEnabled = requestedProperties.containsKey("isHnsEnabled")
                ? Boolean.TRUE.equals(requestedProperties.get("isHnsEnabled"))
                : existingProperties.containsKey("isHnsEnabled")
                        ? existingHnsEnabled
                        : config.services().blob().hierarchicalNamespaceAccounts().contains(account);
        String accountId = existing.map(StorageAccountArmService::idOf).orElse(id.id());
        Map<String, Object> written = accounts.createOrUpdate(id,
                ignored -> document(accountId, account, body, existingProperties, hnsEnabled,
                        defaults.defaultLocation(req.scope()), config.tls().enabled())).stored().value();
        blobHandler.setHierarchicalNamespaceEnabled(account, hnsEnabled);
        syncAccountSettings(account, ArmJson.cast(written.get("properties")));
        gate.reopen(account);
        LOG.infov("ARM: created storage account {0}", account);
        return Response.ok(served(written)).build();
    }

    static Map<String, Object> document(String id, String account, Map<String, Object> body,
                                        Map<String, Object> existingProperties,
                                        boolean hnsEnabled, String defaultLocation, boolean tlsEnabled) {
        String location = ArmJson.string(body, "location", defaultLocation);
        // Return domain-based storage endpoints so the azurerm provider and SDKs can parse the account name.
        // Advertise HTTPS when TLS is enabled (standard port 443) and HTTP otherwise.
        Map<String, Object> resource = new LinkedHashMap<>();
        resource.put("id", id);
        resource.put("name", account);
        resource.put("type", ACCOUNT_TYPE);
        resource.put("location", location);
        Map<String, Object> tags = tags(body.get("tags"));
        if (tags != null) {
            resource.put("tags", tags);
        }
        String skuName = ArmJson.string(ArmJson.cast(body.get("sku")), "name", "Standard_LRS");
        resource.put("sku", Map.of("name", skuName, "tier", skuName.startsWith("Premium") ? "Premium" : "Standard"));
        String kind = ArmJson.string(body, "kind", "StorageV2");
        resource.put("kind", kind);
        Map<String, Object> requested = ArmJson.cast(body.get("properties"));
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("supportsHttpsTrafficOnly", false);
        // azurerm rejects an access tier on the kinds that do not have one.
        if (Set.of("StorageV2", "BlobStorage", "FileStorage").contains(kind)) {
            properties.put("accessTier", existingProperties.getOrDefault("accessTier", "Hot"));
        }
        putWritable(properties, requested, READ_ONLY_PROPERTIES);
        properties.put("encryption", encryption(ArmJson.cast(requested.get("encryption"))));
        properties.put("provisioningState", "Succeeded");
        properties.put("isHnsEnabled", hnsEnabled);
        properties.put("primaryEndpoints", primaryEndpoints(account, tlsEnabled));
        properties.put("primaryLocation", location);
        properties.put("statusOfPrimary", "available");
        resource.put("properties", properties);
        return resource;
    }

    private static Map<String, Object> primaryEndpoints(String account, boolean tlsEnabled) {
        String scheme = tlsEnabled ? "https://" : "http://";
        return Map.of(
                "blob",  scheme + account + ".blob.core.windows.net/",
                "dfs",   scheme + account + ".dfs.core.windows.net/",
                "queue", scheme + account + ".queue.core.windows.net/",
                "table", scheme + account + ".table.core.windows.net/");
    }

    /**
     * {@code resource} as served now: its {@code primaryEndpoints} follow the current TLS setting, and under strict
     * storage access an unset {@code allowBlobPublicAccess} reads {@code false}, as the data plane enforces it.
     */
    private Map<String, Object> served(Map<String, Object> resource) {
        return withPublicAccessDefault(withPrimaryEndpoints(resource, config.tls().enabled()),
                config.strictStorageAccess());
    }

    /**
     * A copy of {@code resource} whose unset {@code allowBlobPublicAccess} is {@code false} when {@code strict}, as
     * Azure has defaulted it for new accounts since late 2023. The stored account keeps it unset, so the switch can
     * be turned off again.
     */
    static Map<String, Object> withPublicAccessDefault(Map<String, Object> resource, boolean strict) {
        if (!strict) {
            return resource;
        }
        Map<String, Object> properties = ArmJson.cast(resource.get("properties"));
        if (properties.get("allowBlobPublicAccess") instanceof Boolean) {
            return resource;
        }
        Map<String, Object> copy = new LinkedHashMap<>(resource);
        Map<String, Object> servedProperties = new LinkedHashMap<>(properties);
        servedProperties.put("allowBlobPublicAccess", false);
        copy.put("properties", servedProperties);
        return copy;
    }

    /**
     * A copy of a stored account whose {@code primaryEndpoints} use the scheme {@code tlsEnabled} selects, so an
     * account persisted before TLS was turned on or off advertises the scheme the emulator serves now.
     */
    static Map<String, Object> withPrimaryEndpoints(Map<String, Object> resource, boolean tlsEnabled) {
        Map<String, Object> properties = ArmJson.cast(resource.get("properties"));
        if (!properties.containsKey("primaryEndpoints")) {
            return resource;
        }
        Map<String, Object> copy = new LinkedHashMap<>(resource);
        Map<String, Object> servedProperties = new LinkedHashMap<>(properties);
        servedProperties.put("primaryEndpoints", primaryEndpoints(String.valueOf(resource.get("name")), tlsEnabled));
        copy.put("properties", servedProperties);
        return copy;
    }

    /** Lays {@code requested} over {@code target}, leaving out explicit nulls and the {@code readOnly} names. */
    private static void putWritable(Map<String, Object> target, Map<String, Object> requested, Set<String> readOnly) {
        requested.forEach((name, value) -> {
            if (value != null && !readOnly.contains(name)) {
                target.put(name, value);
            }
        });
    }

    /** The default encryption settings with {@code requested} laid over them, service by service. */
    private static Map<String, Object> encryption(Map<String, Object> requested) {
        Map<String, Object> requestedServices = ArmJson.cast(requested.get("services"));
        Map<String, Object> services = new LinkedHashMap<>();
        for (String service : List.of("blob", "file", "queue", "table")) {
            Map<String, Object> settings = new LinkedHashMap<>(Map.of("enabled", true, "keyType", "Account"));
            putWritable(settings, ArmJson.cast(requestedServices.get(service)), Set.of("lastEnabledTime"));
            services.put(service, settings);
        }
        Map<String, Object> encryption = new LinkedHashMap<>();
        putWritable(encryption, requested, Set.of());
        encryption.put("services", services);
        encryption.putIfAbsent("keySource", "Microsoft.Storage");
        return encryption;
    }

    /**
     * {@code StorageAccounts_Update}: what the body names is merged onto the account and the rest is kept, as the
     * spec's examples answer it. {@code tags} replace the account's; {@code sku} and {@code kind} replace theirs; each
     * updatable property the body names replaces the stored one, {@code encryption} filled in as a PUT fills it.
     * {@code identity}, {@code zones} and {@code placement} are not modelled, as on the PUT.
     */
    private synchronized Response update(AzureRequest req, ArmResourceId id) {
        Map<String, Object> body = ArmJson.parseBodyLenient(req);
        Object tier = ArmJson.cast(body.get("properties")).get("accessTier");
        if (!validAccessTier(tier)) {
            return ArmErrors.error(400, "InvalidValuesForRequestParameters", "Invalid storage account access tier.");
        }
        Optional<Stored<Map<String, Object>>> updated = accounts.update(id, resource -> patched(resource, body));
        updated.ifPresent(stored -> syncAccountSettings(stored.id().name(),
                ArmJson.cast(stored.value().get("properties"))));
        return updated
                .map(stored -> Response.ok(served(stored.value())).build())
                .orElseGet(() -> armNotFound("storageAccounts/" + id.name()));
    }

    private static Map<String, Object> patched(Map<String, Object> resource, Map<String, Object> body) {
        Map<String, Object> tags = tags(body.get("tags"));
        Map<String, Object> updated = tags == null ? new LinkedHashMap<>(resource) : withTags(resource, tags);
        String skuName = ArmJson.string(ArmJson.cast(body.get("sku")), "name", null);
        if (skuName != null) {
            updated.put("sku", Map.of("name", skuName, "tier", skuName.startsWith("Premium") ? "Premium" : "Standard"));
        }
        String kind = ArmJson.string(body, "kind", null);
        if (kind != null) {
            updated.put("kind", kind);
        }
        Map<String, Object> requested = ArmJson.cast(body.get("properties"));
        Map<String, Object> properties = new LinkedHashMap<>(ArmJson.cast(resource.get("properties")));
        requested.forEach((name, value) -> {
            if (value != null && UPDATABLE_PROPERTIES.contains(name)) {
                properties.put(name, name.equals("encryption") ? encryption(ArmJson.cast(value)) : value);
            }
        });
        updated.put("properties", properties);
        return updated;
    }

    private static boolean validAccessTier(Object tier) {
        return tier == null || tier instanceof String value && Set.of("Hot", "Cool", "Cold", "Premium", "Smart").contains(value);
    }

    /** Hands the account settings the Blob data plane enforces to it: the access tier and public access. */
    private void syncAccountSettings(String account, Map<String, Object> properties) {
        syncAccessTier(account, properties);
        blobHandler.setAllowBlobPublicAccess(account, publicAccessAllowed(properties));
    }

    /**
     * The account's {@code allowBlobPublicAccess} as set, else its default: off under strict storage access, as Azure
     * has defaulted it for new accounts since late 2023, and on otherwise, as it has always been here.
     */
    private boolean publicAccessAllowed(Map<String, Object> properties) {
        if (properties.get("allowBlobPublicAccess") instanceof Boolean allowed) {
            return allowed;
        }
        return !config.strictStorageAccess();
    }

    private void syncAccessTier(String account, Map<String, Object> properties) {
        Object tier = properties.get("accessTier");
        if (tier instanceof String value && validAccessTier(value)) {
            blobHandler.setAccountAccessTier(account, value);
        } else {
            if (tier != null) {
                LOG.warnv("Storage account {0} has invalid persisted access tier {1}; using the default", account, tier);
            }
            blobHandler.removeAccountAccessTier(account);
        }
    }

    /** {@code resource} with {@code tags} in place of its own, right after its location. */
    private static Map<String, Object> withTags(Map<String, Object> resource, Map<String, Object> tags) {
        Map<String, Object> updated = new LinkedHashMap<>();
        resource.forEach((key, value) -> {
            if (!key.equals("tags")) {
                updated.put(key, value);
            }
            if (key.equals("location")) {
                updated.put("tags", tags);
            }
        });
        return updated;
    }

    /** A {@code tags} object as sent, or null when the body names none, so an account without tags omits them. */
    private static Map<String, Object> tags(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return null;
        }
        Map<String, Object> tags = new LinkedHashMap<>();
        map.forEach((key, value) -> tags.put(String.valueOf(key), value));
        return tags;
    }

    /**
     * {@code StorageAccounts_Delete}: 200 whether or not there was an account. Its policy and service go with it, and
     * so do its containers, queues and tables with their blobs, messages and entities. Azure deletes all of it (live
     * probe 2026-12-13: an account recreated under the same name is empty), and a container must not outlive the
     * account and serve its stored public level to anonymous callers under a later account.
     *
     * <p>The data plane stops taking writes for the name before the sweep starts, so a write in flight is either swept
     * or refused. It stays closed after the delete, and after a sweep that throws, until a PUT creates the account
     * again. A delete that finds no account closes nothing: the name may be one the data plane uses without ARM.
     */
    private synchronized Response delete(ArmResourceId id) {
        // Keys are held by account name, so only a delete that found the account in this scope drops them. The record
        // goes last: a sweep that throws leaves it in place, so a retried delete finds the account and sweeps again.
        accounts.get(id).ifPresent(stored -> {
            String account = String.valueOf(stored.value().get("name"));
            gate.close(account);
            blobHandler.removeHierarchicalNamespaceOverride(account);
            blobHandler.removeAccountAccessTier(account);
            blobHandler.deleteContainers(account);
            blobHandler.removeServiceProperties(account);
            queueHandler.deleteQueues(account);
            tableHandler.deleteTables(account);
            blobHandler.setAllowBlobPublicAccess(account, true);
            blobHandler.setVersioningEnabled(account, false);
            keys.forget(id.name());
        });
        accounts.delete(id);
        managementPolicies.delete(childId(id.id() + "/managementPolicies/default"));
        blobServices.delete(blobServiceId(id));
        return Response.ok().build();
    }

    /**
     * StorageAccounts_ListKeys: the two keys the data plane verifies this account's requests with. An account that
     * does not exist has no keys. Synchronized with {@link #delete}, so a delete cannot land between the account check
     * and the keys' creation, which would leave keys for a deleted account.
     */
    private synchronized Response listKeys(ArmResourceId accountId, String account) {
        if (accounts.get(accountId).isEmpty()) {
            return armNotFound("storageAccounts/" + account);
        }
        return keysResult(keys.keys(account));
    }

    /**
     * StorageAccounts_RegenerateKey: a new value for the {@code keyName} the body names, the other key untouched,
     * answered with both keys as {@code listKeys} answers them. Synchronized with {@link #delete}, so a delete
     * cannot land between the account check and the new key, which would leave keys for a deleted account.
     */
    private synchronized Response regenerateKey(AzureRequest req, ArmResourceId accountId, String account) {
        if (!"POST".equals(req.method())) {
            return Response.status(405).build();
        }
        if (accounts.get(accountId).isEmpty()) {
            return armNotFound("storageAccounts/" + account);
        }
        // A malformed body throws, which ArmHandler answers as 400 InvalidRequestContent.
        Object keyName = ArmJson.parseBodyStrict(req).get("keyName");
        return keys.regenerate(account, keyName instanceof String name ? name : "")
                .map(StorageAccountArmService::keysResult)
                .orElseGet(() -> invalidContent("keyName must be key1 or key2."));
    }

    /** A StorageAccountListKeysResult: each key with its value, its permissions and when it was created. */
    private static Response keysResult(List<StorageAccountKeys.AccountKey> accountKeys) {
        return Response.ok(Map.of("keys", accountKeys.stream()
                .map(key -> Map.of("creationTime", key.creationTime().toString(), "keyName", key.keyName(),
                        "value", key.value(), "permissions", "Full"))
                .toList())).build();
    }

    // ── Blob Container (via ARM) ──────────────────────────────────────────────

    /**
     * {@code BlobContainers_Create} (PUT), {@code _Update} (PATCH), {@code _Get} and {@code _Delete}. The container,
     * its {@code publicAccess} and its {@code metadata} live in the data plane, so what is set on either plane reads
     * back on both. A body without {@code publicAccess} or {@code metadata} leaves that as it is.
     */
    private Response handleBlobContainer(AzureRequest req, String path, String method,
                                         StorageAccountGate.Admission admission) {
        String account   = admission.account();
        String container = ArmPaths.afterSegment(path, "/containers/", "unknown");

        return switch (method) {
            case "PUT", "PATCH" -> writeBlobContainer(req, path, admission, container);
            // BlobContainers_Get: the same ETag, Last-Modified and level the PUT and the data plane answer.
            case "GET" -> blobHandler.containerVersion(account, container)
                    .map(version -> Response.ok(blobContainer(path, account, container, version)).build())
                    .orElseGet(StorageAccountArmService::containerNotFound);
            case "DELETE" -> deleteBlobContainer(account, container);
            default -> Response.status(405).build();
        };
    }

    /**
     * PUT creates the container (201) or updates the existing one (200); PATCH only updates, and a missing container
     * is a 404. A public level on an account whose {@code allowBlobPublicAccess} is false is refused, as the data
     * plane refuses it.
     */
    private Response writeBlobContainer(AzureRequest req, String path, StorageAccountGate.Admission admission,
                                        String container) {
        String account = admission.account();
        Map<String, Object> properties = ArmJson.cast(ArmJson.parseBodyLenient(req).get("properties"));
        Object requested = properties.get("publicAccess");
        String level = publicAccessHeader(requested);
        if (requested != null && level == null) {
            return ArmErrors.error(400, "InvalidValuesForRequestParameters",
                    "Invalid value for publicAccess: must be None, Blob or Container.");
        }
        if (level != null && !"none".equals(level) && !blobHandler.publicAccessAllowed(account)) {
            return ArmErrors.error(409, "PublicAccessNotPermitted",
                    "Public access is not permitted on this storage account.");
        }
        Object requestedMetadata = properties.get("metadata");
        Map<String, String> metadata = containerMetadata(requestedMetadata);
        if (requestedMetadata != null && metadata == null) {
            return ArmErrors.error(400, "InvalidValuesForRequestParameters",
                    "Invalid value for metadata: must be an object of string values.");
        }
        Optional<AzureErrorResponse> invalidMetadata = metadata == null
                ? Optional.empty() : BlobServiceHandler.containerMetadataRefusal(metadata);
        if (invalidMetadata.isPresent()) {
            return ArmErrors.error(400, "ContainerOperationFailure", invalidMetadata.get().Message());
        }
        if ("PATCH".equals(req.method())) {
            return blobHandler.updateContainer(admission, container, level, metadata)
                    .map(version -> Response.ok(blobContainer(path, account, container, version)).build())
                    .orElseGet(StorageAccountArmService::containerNotFound);
        }
        return blobHandler.ensureContainer(admission, container, level, metadata)
                .map(version -> Response.status(version.created() ? 201 : 200)
                        .entity(blobContainer(path, account, container, version)).build())
                .orElseGet(() -> armNotFound("storageAccounts/" + account));
    }

    /** {@code BlobContainers_List}: every container of the account, as a ListContainerItems. */
    private Response listBlobContainers(String path, String method, String account) {
        if (!"GET".equals(method)) {
            return Response.status(405).build();
        }
        List<Map<String, Object>> items = blobHandler.containerNames(account).stream()
                .flatMap(name -> blobHandler.containerVersion(account, name)
                        .map(version -> blobContainer(path + "/" + name, account, name, version)).stream())
                .toList();
        return Response.ok(Map.of("value", items)).build();
    }

    /**
     * BlobContainers_Delete: 200 when it deleted the container, 204 when there was none. ARM sends no lease ID, so a
     * container with an active lease is kept. The 409 is inferred: Microsoft documents the message for this case but
     * not the status.
     */
    private Response deleteBlobContainer(String account, String container) {
        return switch (blobHandler.deleteContainer(account, container)) {
            case DELETED -> Response.status(200).build();
            case NOT_FOUND -> Response.status(204).build();
            case LEASED -> ArmErrors.error(409, "LeaseIdMissing", BlobLeaseService.CONTAINER_LEASE_ID_MISSING);
        };
    }

    private static Response containerNotFound() {
        return ArmErrors.error(404, "ContainerNotFound", "The specified container does not exist.");
    }

    /**
     * The data-plane {@code x-ms-blob-public-access} value for an ARM {@code publicAccess} ({@code None},
     * {@code Blob} or {@code Container}, in any casing), or {@code null} when it is none of them.
     */
    private static String publicAccessHeader(Object publicAccess) {
        if (!(publicAccess instanceof String value)) {
            return null;
        }
        String level = value.toLowerCase(Locale.ROOT);
        if (!Set.of("none", "blob", "container").contains(level)) {
            return null;
        }
        return level;
    }

    /**
     * The ARM {@code metadata} object as name-value pairs, or {@code null} when it is absent or not an object whose
     * values are all strings.
     */
    private static Map<String, String> containerMetadata(Object metadata) {
        if (!(metadata instanceof Map<?, ?> entries)) {
            return null;
        }
        Map<String, String> pairs = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : entries.entrySet()) {
            if (!(entry.getValue() instanceof String value)) {
                return null;
            }
            pairs.put(String.valueOf(entry.getKey()), value);
        }
        return pairs;
    }

    /**
     * A data-plane lease value as ARM spells it: {@code locked} is {@code Locked}, {@code breaking} is
     * {@code Breaking}, {@code infinite} is {@code Infinite} (the LeaseStatus, LeaseState and LeaseDuration enums).
     */
    private static String armLeaseValue(String dataPlaneValue) {
        return Character.toUpperCase(dataPlaneValue.charAt(0)) + dataPlaneValue.substring(1);
    }

    /** The ARM {@code publicAccess} for a stored data-plane level: {@code Blob}, {@code Container} or {@code None}. */
    private static String armPublicAccess(String level) {
        if ("blob".equals(level)) {
            return "Blob";
        }
        if ("container".equals(level)) {
            return "Container";
        }
        return "None";
    }

    /**
     * A BlobContainer resource with the container's stored ETag, Last-Modified and public access level, and the
     * lease the data plane holds on it (Lease Container), so ARM never reports a leased container as available.
     */
    private Map<String, Object> blobContainer(String path, String account, String container,
                                              BlobServiceHandler.ContainerVersion version) {
        BlobLeaseService.LeaseView lease = blobHandler.containerLease(account, container);
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("publicAccess", armPublicAccess(version.publicAccess()));
        props.put("leaseStatus", armLeaseValue(lease.status()));
        props.put("leaseState", armLeaseValue(lease.state()));
        if (lease.duration() != null) {
            props.put("leaseDuration", armLeaseValue(lease.duration()));
        }
        props.put("lastModifiedTime", version.lastModified().truncatedTo(ChronoUnit.SECONDS).toString());
        props.put("metadata", version.metadata());
        return Map.of(
                "id",         path,
                "name",       container,
                "type",       "Microsoft.Storage/storageAccounts/blobServices/containers",
                "etag",       version.etag(),
                "properties", props);
    }

    // ── Queue Resource (via ARM) ──────────────────────────────────────────────

    private Response handleQueueResource(String path, String method, StorageAccountGate.Admission admission) {
        String account = admission.account();
        String queue   = ArmPaths.afterSegment(path, "/queues/", "unknown");

        return switch (method) {
            case "PUT" -> {
                if (!queueHandler.ensureQueue(admission, queue)) {
                    yield armNotFound("storageAccounts/" + account);
                }
                // Queue_Create declares 200 only, for a new queue and an existing one alike.
                yield Response.ok(Map.of(
                        "id",         path,
                        "name",       queue,
                        "type",       "Microsoft.Storage/storageAccounts/queueServices/queues",
                        "properties", Map.of()
                )).build();
            }
            case "GET" -> queueHandler.queueExists(account, queue)
                    ? Response.ok(Map.of(
                            "id",         path,
                            "name",       queue,
                            "type",       "Microsoft.Storage/storageAccounts/queueServices/queues",
                            "properties", Map.of()
                    )).build()
                    : ArmErrors.error(404, "QueueNotFound", "The specified queue does not exist.");
            // Queue_Delete declares 204 only, whether or not the queue existed.
            case "DELETE" -> {
                queueHandler.deleteQueue(account, queue);
                yield Response.noContent().build();
            }
            default -> Response.status(405).build();
        };
    }

    // ── Resource index, global names, reset ─────────────────────────────────

    @Override
    public List<Map<String, Object>> indexEntries(ArmScope scope) {
        return documents(scope);
    }

    @Override
    public List<Claim> globalNames() {
        return accounts.all().stream()
                .map(stored -> new Claim(CloudSuffix.BLOB, stored.id().name(), stored.id()))
                .toList();
    }

    @Override
    public boolean holds(CloudSuffix suffix, String name, ArmResourceId owner) {
        return suffix == CloudSuffix.BLOB
                && accounts.get(owner).filter(stored -> name.equalsIgnoreCase(stored.id().name())).isPresent();
    }

    /**
     * Synchronized with {@link #delete}, and opens the gate again once the records are gone: a delete that overlaps
     * the reset either finishes first or finds no account to close.
     */
    @Override
    public synchronized void clear() {
        accounts.clear();
        managementPolicies.clear();
        blobServices.clear();
        gate.clear();
    }

    private static CloudProfile cloud(AzureRequest req) {
        return req.scope() == null ? CloudCatalog.forNameOrPublic(CloudCatalog.PUBLIC_CLOUD) : req.scope().cloud();
    }

    private static Response armNotFound(String path) {
        return ArmErrors.notFound("Resource not found: " + path);
    }
}
