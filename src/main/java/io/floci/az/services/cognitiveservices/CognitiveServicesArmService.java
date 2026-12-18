package io.floci.az.services.cognitiveservices;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.arm.ArmErrors;
import io.floci.az.core.arm.ArmJson;
import io.floci.az.core.arm.ArmProviderService;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.ArmResourceStore;
import io.floci.az.core.arm.ArmResourceStore.Stored;
import io.floci.az.core.arm.ArmResources;
import io.floci.az.core.arm.ArmScope;
import io.floci.az.core.arm.StoreIndexSource;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudDefaults;
import io.floci.az.core.cloud.CloudProfile;
import io.floci.az.core.cloud.CloudSuffix;
import io.floci.az.core.cloud.ScopeContext;
import io.floci.az.services.managedidentity.ArmIdentities;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Microsoft.CognitiveServices's management plane: Azure AI services accounts (Azure OpenAI among them), their model
 * deployments, their keys, and the soft-deleted accounts a delete leaves. Reached through {@code ArmHandler}'s
 * provider lane, inside the ARM request gate, which checks each account name ({@link CognitiveServicesArmSurface})
 * before a PUT gets here. There is no data plane: {@code properties.endpoint} names where Azure would serve one.
 *
 * <pre>
 *   PUT/GET/PATCH/DELETE .../providers/Microsoft.CognitiveServices/accounts/{name}
 *   GET    .../providers/Microsoft.CognitiveServices/accounts                       (resource group or subscription)
 *   POST   .../accounts/{name}/listKeys, .../accounts/{name}/regenerateKey
 *   PUT/GET/DELETE .../accounts/{name}/deployments/{deployment}, GET .../accounts/{name}/deployments
 *   GET    /subscriptions/{sub}/providers/Microsoft.CognitiveServices/deletedAccounts
 *   GET/DELETE /subscriptions/{sub}/providers/Microsoft.CognitiveServices/locations/{location}/resourceGroups/{rg}/
 *          deletedAccounts/{name}
 * </pre>
 *
 * <p>Shapes follow the 2026-03-01 spec azurerm pins and the responses Azure gave the az CLI's
 * {@code cognitiveservices} test recordings:
 * <ul>
 *   <li>A create answers {@code 201}, an update {@code 200}. Azure answers a create with an
 *       {@code Azure-AsyncOperation} header and polls to {@code Succeeded}; floci-az completes the write first, so the
 *       body already reads {@code Succeeded} and no header is sent.</li>
 *   <li>{@code properties.endpoint} is {@code https://{customSubDomainName}.openai.azure.com/} for an {@code OpenAI}
 *       account with a custom subdomain, {@code https://{customSubDomainName}.cognitiveservices.azure.com/} for any
 *       other kind with one, and the regional {@code https://{location}.api.cognitive.microsoft.com/} without one. The
 *       suffixes come from the request's cloud, the public cloud's standing in where the catalog has none.</li>
 *   <li>{@code location} is echoed as the request spelled it ({@code SOUTHCENTRALUS} stays upper case).</li>
 *   <li>Keys are 32 hex characters, generated on create and on {@code regenerateKey}, and returned only by
 *       {@code listKeys} and {@code regenerateKey}.</li>
 *   <li>A delete leaves a {@code Microsoft.CognitiveServices/deletedAccounts} record with the account's kind, sku,
 *       location and properties plus {@code deletionDate} and {@code scheduledPurgeDate} (48 hours later). A PUT with
 *       {@code properties.restore: true} brings the account back as it was, its keys included; a purge removes the
 *       record. The account's deployments go with the delete.</li>
 * </ul>
 *
 * <p>A plain create over a soft-deleted name is not refused: no local source gives Azure's answer, so the deleted
 * record is dropped and the create goes ahead, as Key Vault does.
 */
@ApplicationScoped
public class CognitiveServicesArmService implements ArmProviderService, StoreIndexSource, Resettable {

    private static final Logger LOG = Logger.getLogger(CognitiveServicesArmService.class);

    /** The {@link StorageFactory} backend every type lives in, and its storage-mode key. */
    static final String STORE = "cognitiveservices";

    private static final String NAMESPACE = CognitiveServicesArmSurface.NAMESPACE;
    static final String ACCOUNT_TYPE = NAMESPACE + "/" + CognitiveServicesArmSurface.ACCOUNTS;
    static final String DEPLOYMENT_TYPE = NAMESPACE + "/" + CognitiveServicesArmSurface.DEPLOYMENTS;

    /** A deleted account's id type, which {@link #deletedAccounts} is keyed by. */
    private static final String DELETED_ACCOUNT_ID_TYPE = NAMESPACE + "/locations/resourceGroups/deletedAccounts";

    /** The {@code type} a deleted account answers with, as Azure spells it: without the location and group. */
    static final String DELETED_ACCOUNT_TYPE = NAMESPACE + "/deletedAccounts";

    /** An account's own path or one below it: group 1 the name, group 2 the rest without its leading slash. */
    private static final Pattern ACCOUNT_PATH = Pattern.compile(
        ".*/providers/Microsoft\\.CognitiveServices/accounts/([^/?]+)(?:/([^?]*?))?/?([?].*)?",
        Pattern.CASE_INSENSITIVE);

    /** A deleted account's path, in any case: group 1 the location, group 2 the resource group, group 3 the name. */
    private static final Pattern DELETED_ACCOUNT_PATH = Pattern.compile(
        "subscriptions/[^/]+/providers/Microsoft\\.CognitiveServices/locations/([^/?]+)/resourceGroups/([^/?]+)"
            + "/deletedAccounts/([^/?]+)/?([?].*)?",
        Pattern.CASE_INSENSITIVE);

    /** Where an account document keeps its keys. Never returned to a client. */
    private static final String KEYS = "_keys";

    /** The kind whose custom subdomain lives under the OpenAI suffix. */
    private static final String OPENAI_KIND = "OpenAI";

    /**
     * The {@code endpoints} an {@code OpenAI} account lists, each at the account's endpoint: the keys Azure returned
     * for one in the az CLI's {@code test_cognitiveservices_deployment} recording.
     */
    private static final List<String> OPENAI_ENDPOINT_NAMES = List.of(
        "OpenAI Language Model Instance API", "OpenAI Dall-E API", "OpenAI Sora API", "OpenAI Moderations API",
        "OpenAI Whisper API", "OpenAI Model Scaleset API", "OpenAI Realtime API", "Token Service API",
        "Azure OpenAI Legacy API - Latest moniker");

    /** Soft-deleted accounts are purged this long after the delete, as Azure's {@code scheduledPurgeDate} shows. */
    private static final long PURGE_AFTER_HOURS = 48;

    /**
     * The {@code AccountProperties} a client sets and reads back as sent. Stored only: nothing in floci-az enforces
     * them.
     */
    private static final List<String> STORED_ACCOUNT_SETTINGS = List.of(
        "customSubDomainName", "publicNetworkAccess", "disableLocalAuth", "networkAcls", "networkInjections",
        "encryption", "userOwnedStorage", "apiProperties", "restrictOutboundNetworkAccess", "allowedFqdnList",
        "dynamicThrottlingEnabled", "allowProjectManagement", "associatedProjects", "defaultProject",
        "amlWorkspace", "raiMonitorConfig", "migrationToken", "storedCompletionsDisabled");

    /** The {@code DeploymentProperties} a client sets and reads back as sent. */
    private static final List<String> STORED_DEPLOYMENT_SETTINGS = List.of(
        "model", "raiPolicyName", "versionUpgradeOption", "dynamicThrottlingEnabled", "scaleSettings",
        "capacitySettings", "parentDeploymentName", "spilloverDeploymentName", "deploymentState", "serviceTier");

    /** The {@code versionUpgradeOption} Azure fills in when a deployment does not set one. */
    private static final String DEFAULT_VERSION_UPGRADE = "OnceNewDefaultVersionAvailable";


    private final EmulatorConfig config;
    private final ArmResourceStore<Map<String, Object>> accounts;
    private final ArmResourceStore<Map<String, Object>> deployments;
    private final ArmResourceStore<Map<String, Object>> deletedAccounts;
    private final ArmIdentities identities;

    /** Created per instance, at run time: a static one would be built into the native image's heap. */
    private final SecureRandom random = new SecureRandom();

    /**
     * Serializes every write: an account delete sweeps its deployments and records the deleted account, so a
     * deployment write, an account create or a restore that interleaved with it could leave a deployment under a
     * missing account or an account beside its own deleted record.
     */
    private final Object writeLock = new Object();
    private final CloudDefaults defaults;

    @Inject
    public CognitiveServicesArmService(EmulatorConfig config, StorageFactory storageFactory, ArmIdentities identities,
                                       CloudDefaults defaults) {
        this.config = config;
        this.accounts = ArmResourceStore.create(storageFactory, STORE, ACCOUNT_TYPE, documentType(),
            CognitiveServicesArmService::idOf, key -> false);
        this.deployments = ArmResourceStore.create(storageFactory, STORE, DEPLOYMENT_TYPE, documentType(),
            CognitiveServicesArmService::idOf, key -> false);
        this.deletedAccounts = ArmResourceStore.create(storageFactory, STORE, DELETED_ACCOUNT_ID_TYPE,
            documentType(), CognitiveServicesArmService::idOf, key -> false);
        this.identities = identities;
        this.defaults = defaults;
    }

    @SuppressWarnings("unchecked")
    private static Class<Map<String, Object>> documentType() {
        return (Class<Map<String, Object>>) (Class<?>) Map.class;
    }

    private static String idOf(Map<String, Object> document) {
        return String.valueOf(document.get("id"));
    }

    @Override
    public Set<String> providerNamespaces() {
        return Set.of(NAMESPACE);
    }

    @Override
    public boolean armEnabled() {
        return config.services().cognitiveServices().enabled();
    }

    @Override
    public boolean servesSubscriptionPaths() {
        return true;
    }

    @Override
    public Response handleArm(AzureRequest req, String path, String method, String sub) {
        if ("GET".equals(method)) {
            return dispatch(req, path, method, sub);
        }
        synchronized (writeLock) {
            return dispatch(req, path, method, sub);
        }
    }

    /**
     * Every write parses its body strictly: a body that is not a JSON object answers ARM's
     * {@code 400 InvalidRequestContent} before anything is stored, rather than reading as empty and resetting the
     * resource's settings.
     */
    private Response dispatch(AzureRequest req, String path, String method, String sub) {
        try {
            return route(req, path, method, sub);
        } catch (ArmJson.InvalidBodyException e) {
            return ArmErrors.error(400, "InvalidRequestContent",
                "The request content was invalid and could not be deserialized.");
        }
    }

    private Response route(AzureRequest req, String path, String method, String sub) {
        // A deleted account's path names its resource group after the provider, so it is a subscription path.
        Matcher deleted = DELETED_ACCOUNT_PATH.matcher(path);
        if (deleted.matches()) {
            return deletedAccount(req, method, sub, deleted);
        }
        // The resource group the request gate resolved from the path.
        Optional<String> rg = Optional.ofNullable(req.scope()).map(scope -> scope.resourceGroup());
        return rg.isPresent()
            ? handleResourceGroupPath(req, path, method, sub, rg.get())
            : handleSubscriptionPath(req, path, method, sub);
    }

    // ── Subscription level ──────────────────────────────────────────────────

    private Response handleSubscriptionPath(AzureRequest req, String path, String method, String sub) {
        if (path.matches("subscriptions/[^/?]+/providers/(?i:Microsoft\\.CognitiveServices/deletedAccounts)/?"
                + "([?].*)?")) {
            return "GET".equals(method) ? listDeletedAccounts(sub) : Response.status(405).build();
        }
        if (path.matches("subscriptions/[^/?]+/providers/(?i:Microsoft\\.CognitiveServices/accounts)/?([?].*)?")) {
            return "GET".equals(method) ? list(accounts, new ArmScope(sub, null)) : Response.status(405).build();
        }
        return armNotFound(path);
    }

    /** {@code DeletedAccounts_Get} and {@code DeletedAccounts_Purge}. */
    private Response deletedAccount(AzureRequest req, String method, String sub, Matcher path) {
        ArmResourceId id = deletedAccountId(cloud(req), sub, path.group(1), path.group(2), path.group(3));
        return switch (method) {
            case "GET" -> deletedAccounts.get(id)
                .map(stored -> Response.ok(deletedAccountResponse(stored.value())).build())
                .orElseGet(() -> armNotFound("deletedAccounts/" + id.name()));
            case "DELETE" -> purge(id);
            default -> Response.status(405).build();
        };
    }

    // ── Resource group level ────────────────────────────────────────────────

    /**
     * An account's own path, its {@code listKeys} and {@code regenerateKey} actions and its deployments reach the
     * handlers below. Any other path under an account is a child operation floci-az does not serve, so it answers ARM
     * 404 rather than reading or writing the account.
     */
    private Response handleResourceGroupPath(AzureRequest req, String path, String method, String sub, String rg) {
        if (path.matches(".*/providers/(?i:Microsoft\\.CognitiveServices/accounts)/?([?].*)?")) {
            return "GET".equals(method) ? list(accounts, new ArmScope(sub, rg)) : Response.status(405).build();
        }
        Matcher account = ACCOUNT_PATH.matcher(path);
        if (!account.matches()) {
            return armNotFound(path);
        }
        ArmResourceId accountId = accountId(sub, rg, account.group(1));
        String rest = account.group(2) == null ? "" : account.group(2);
        if (rest.isEmpty()) {
            return account(req, method, accountId);
        }
        String lower = rest.toLowerCase(Locale.ROOT);
        if (lower.equals("listkeys")) {
            return "POST".equals(method) ? listKeys(accountId) : Response.status(405).build();
        }
        if (lower.equals("regeneratekey")) {
            return "POST".equals(method) ? regenerateKey(req, accountId) : Response.status(405).build();
        }
        if (lower.equals("deployments")) {
            return "GET".equals(method) ? listDeployments(accountId) : Response.status(405).build();
        }
        if (lower.startsWith("deployments/") && !rest.substring("deployments/".length()).contains("/")) {
            return deployment(req, method, accountId, rest.substring("deployments/".length()));
        }
        return armNotFound(path);
    }

    private Response account(AzureRequest req, String method, ArmResourceId id) {
        return switch (method) {
            case "PUT" -> createOrUpdateAccount(req, id);
            case "PATCH" -> updateAccount(req, id);
            case "GET" -> accounts.get(id)
                .map(stored -> Response.ok(accountResponse(stored.value())).build())
                .orElseGet(() -> armNotFound("accounts/" + id.name()));
            case "DELETE" -> {
                accounts.delete(id).ifPresent(deleted -> softDelete(req, deleted));
                yield Response.ok().build();
            }
            default -> Response.status(405).build();
        };
    }

    // ── Accounts ────────────────────────────────────────────────────────────

    /**
     * {@code Accounts_Create}. A re-PUT keeps the id, name, keys, {@code internalId} and {@code dateCreated} the
     * account was created with. {@code properties.restore: true} brings back the deleted account of this name in this
     * resource group, with what the request sets over it; without a deleted account it is an ordinary create.
     */
    private Response createOrUpdateAccount(AzureRequest req, ArmResourceId id) {
        Map<String, Object> request = ArmJson.parseBodyStrict(req);
        Optional<Response> malformed = malformedIdentity(request);
        if (malformed.isPresent()) {
            return malformed.get();
        }
        Optional<Stored<Map<String, Object>>> deleted = deletedAccountNamed(id);
        Map<String, Object> body = isRestore(request) && deleted.isPresent()
            ? restoring(deleted.get().value(), request)
            : request;
        // What the restored account keeps (keys, internalId, dateCreated), under the account's own id.
        Optional<Map<String, Object>> restoredFrom = isRestore(request)
            ? deleted.map(stored -> {
                Map<String, Object> kept = new LinkedHashMap<>(stored.value());
                kept.remove("id");
                return kept;
            })
            : Optional.empty();
        CloudProfile cloud = cloud(req);
        String defaultLocation = defaults.defaultLocation(req.scope());
        ArmResourceStore.Written<Map<String, Object>> written = accounts.createOrUpdate(id,
            existing -> accountDocument(body, existing.or(() -> restoredFrom), id, cloud, defaultLocation,
                req.scope()));
        deleted.ifPresent(stored -> deletedAccounts.delete(stored.id()));
        Map<String, Object> account = written.stored().value();
        LOG.infov("ARM: {0} cognitive services account {1} (endpoint={2})",
            written.created() ? "created" : "updated", account.get("name"),
            ArmJson.cast(account.get("properties")).get("endpoint"));
        return Response.status(written.created() ? 201 : 200).entity(accountResponse(account)).build();
    }

    private Map<String, Object> accountDocument(Map<String, Object> body, Optional<Map<String, Object>> existing,
                                                ArmResourceId id, CloudProfile cloud, String defaultLocation,
                                                ScopeContext scope) {
        Map<String, Object> previous = existing.orElse(Map.of());
        Map<String, Object> previousProps = previous.get("properties") instanceof Map<?, ?> map
            ? ArmJson.cast(map) : Map.of();
        Map<String, Object> bodyProps = body.get("properties") instanceof Map<?, ?> map
            ? ArmJson.cast(map) : Map.of();
        String location = ArmJson.string(body, "location", ArmJson.string(previous, "location", defaultLocation));
        String kind = ArmJson.string(body, "kind", ArmJson.string(previous, "kind", ""));
        String now = Instant.now().toString();

        Map<String, Object> properties = new LinkedHashMap<>();
        copySettings(STORED_ACCOUNT_SETTINGS, bodyProps, properties);
        String endpoint = endpoint(cloud, kind, location, ArmJson.string(properties, "customSubDomainName", null));
        properties.put("endpoint", endpoint);
        properties.put("internalId", ArmJson.string(previousProps, "internalId", hex(16)));
        properties.put("dateCreated", ArmJson.string(previousProps, "dateCreated", now));
        properties.put("isMigrated", false);
        properties.putIfAbsent("publicNetworkAccess", "Enabled");
        properties.putIfAbsent("allowProjectManagement", false);
        properties.put("privateEndpointConnections", List.of());
        properties.put("capabilities", List.of());
        properties.put("endpoints", endpoints(kind, endpoint));
        properties.put("provisioningState", "Succeeded");

        Map<String, Object> resource = new LinkedHashMap<>();
        resource.put("id", ArmJson.string(previous, "id", id.id()));
        resource.put("name", ArmJson.string(previous, "name", id.name()));
        resource.put("type", ACCOUNT_TYPE);
        resource.put("etag", "\"" + UUID.randomUUID() + "\"");
        resource.put("location", location);
        resource.put("kind", kind);
        resource.put("sku", body.get("sku") instanceof Map<?, ?> sku ? ArmJson.cast(sku)
            : previous.getOrDefault("sku", Map.of("name", "S0")));
        if (body.get("tags") instanceof Map<?, ?> tags) {
            resource.put("tags", ArmJson.cast(tags));
        }
        identity(body, previous.get("identity"), scope).ifPresent(value -> resource.put("identity", value));
        resource.put("properties", properties);
        resource.put("systemData", Map.of(
            "createdAt", previous.get("systemData") instanceof Map<?, ?> data
                ? String.valueOf(data.get("createdAt")) : now,
            "lastModifiedAt", now));
        resource.put(KEYS, previous.get(KEYS) instanceof Map<?, ?> keys
            ? ArmJson.cast(keys) : Map.of("key1", hex(16), "key2", hex(16)));
        return resource;
    }

    /**
     * {@code Accounts_Update}: merges the patch into the stored account and answers 200 with it. What the body omits
     * stays as it is, {@code tags} replace the stored tags whole, and the properties the service generates are never
     * taken from the body.
     */
    private Response updateAccount(AzureRequest req, ArmResourceId id) {
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        Optional<Response> malformed = malformedIdentity(body);
        if (malformed.isPresent()) {
            return malformed.get();
        }
        Map<String, Object> patch = body.get("properties") instanceof Map<?, ?> map ? ArmJson.cast(map) : Map.of();
        CloudProfile cloud = cloud(req);
        Optional<Stored<Map<String, Object>>> updated = accounts.update(id, account -> {
            Map<String, Object> properties = new LinkedHashMap<>(ArmJson.cast(account.get("properties")));
            copySettings(STORED_ACCOUNT_SETTINGS, patch, properties);
            String kind = ArmJson.string(account, "kind", "");
            String endpoint = endpoint(cloud, kind, String.valueOf(account.get("location")),
                ArmJson.string(properties, "customSubDomainName", null));
            properties.put("endpoint", endpoint);
            properties.put("endpoints", endpoints(kind, endpoint));
            Map<String, Object> document = new LinkedHashMap<>(account);
            document.put("properties", properties);
            document.put("etag", "\"" + UUID.randomUUID() + "\"");
            if (body.get("tags") instanceof Map<?, ?> tags) {
                document.put("tags", ArmJson.cast(tags));
            }
            if (body.get("sku") instanceof Map<?, ?> sku) {
                document.put("sku", ArmJson.cast(sku));
            }
            document.remove("identity");
            identity(body, account.get("identity"), req.scope()).ifPresent(value -> document.put("identity", value));
            return document;
        });
        return updated
            .map(stored -> Response.ok(accountResponse(stored.value())).build())
            .orElseGet(() -> armNotFound("accounts/" + id.name()));
    }

    /**
     * The account's endpoint: under its custom subdomain when it has one, at the regional host when it does not. The
     * catalog leaves a suffix unsettled in a cloud no local source covers; the public cloud's stands in there.
     */
    private static String endpoint(CloudProfile cloud, String kind, String location, String customSubDomainName) {
        if (customSubDomainName == null || customSubDomainName.isBlank()) {
            return "https://" + CloudCatalog.normalizeLocation(cloud, location) + "."
                + suffix(cloud, CloudSuffix.COGNITIVE_REGIONAL) + "/";
        }
        CloudSuffix suffix = OPENAI_KIND.equalsIgnoreCase(kind) ? CloudSuffix.OPENAI : CloudSuffix.COGNITIVE;
        return "https://" + customSubDomainName.toLowerCase(Locale.ROOT) + "." + suffix(cloud, suffix) + "/";
    }

    private static String suffix(CloudProfile cloud, CloudSuffix suffix) {
        return cloud.suffix(suffix)
            .or(() -> CloudCatalog.forNameOrPublic(CloudCatalog.PUBLIC_CLOUD).suffix(suffix))
            .orElseThrow();
    }

    /**
     * {@code properties.endpoints}: an {@code OpenAI} account lists its APIs, any other kind its own kind, each at the
     * account's endpoint.
     */
    private static Map<String, Object> endpoints(String kind, String endpoint) {
        Map<String, Object> endpoints = new LinkedHashMap<>();
        if (OPENAI_KIND.equalsIgnoreCase(kind)) {
            OPENAI_ENDPOINT_NAMES.forEach(name -> endpoints.put(name, endpoint));
        } else if (!kind.isEmpty()) {
            endpoints.put(kind, endpoint);
        }
        return endpoints;
    }

    /**
     * The {@code identity} to store, resolved by {@link ArmIdentities} as every provider taking a managed identity
     * resolves it: a system-assigned principal kept across writes with the request's tenant, and each user-assigned
     * identity's ids read from the Managed Identity store. A write that sends no identity keeps the stored one.
     */
    private Optional<Map<String, Object>> identity(Map<String, Object> body, Object stored, ScopeContext scope) {
        Map<String, Object> previous = stored instanceof Map<?, ?> old ? ArmJson.cast(old) : null;
        if (!body.containsKey("identity")) {
            return Optional.ofNullable(previous);
        }
        return Optional.ofNullable(identities.resolve(body.get("identity"), previous, scope));
    }

    /**
     * A {@code 400} for an {@code identity} that is not an object or names no {@code ManagedServiceIdentityType}, which
     * {@link ArmIdentities#resolve} would otherwise read as {@code None} and so drop the account's identity and its
     * principal. No source gives Azure's code for this account type; ARM's generic {@code InvalidRequestContent}
     * stands in.
     */
    private static Optional<Response> malformedIdentity(Map<String, Object> body) {
        return ArmIdentities.malformed(body.get("identity"), "a Cognitive Services account")
            .map(message -> ArmErrors.error(400, "InvalidRequestContent", message));
    }

    // ── Keys ────────────────────────────────────────────────────────────────

    /** {@code Accounts_ListKeys}: {@code {key1, key2}}. */
    private Response listKeys(ArmResourceId id) {
        return accounts.get(id)
            .map(stored -> Response.ok(ArmJson.cast(stored.value().get(KEYS))).build())
            .orElseGet(() -> armNotFound("accounts/" + id.name()));
    }

    /** {@code Accounts_RegenerateKey}: {@code keyName} {@code Key1} or {@code Key2}; answers both keys. */
    private Response regenerateKey(AzureRequest req, ArmResourceId id) {
        String keyName = ArmJson.string(ArmJson.parseBodyStrict(req), "keyName", "");
        String field = switch (keyName.toLowerCase(Locale.ROOT)) {
            case "key1" -> "key1";
            case "key2" -> "key2";
            default -> null;
        };
        if (field == null) {
            return ArmErrors.error(400, "InvalidRequestContent",
                "The keyName '" + keyName + "' is invalid: it must be Key1 or Key2.");
        }
        Optional<Stored<Map<String, Object>>> updated = accounts.update(id, account -> {
            Map<String, Object> keys = new LinkedHashMap<>(ArmJson.cast(account.get(KEYS)));
            keys.put(field, hex(16));
            Map<String, Object> document = new LinkedHashMap<>(account);
            document.put(KEYS, keys);
            return document;
        });
        return updated
            .map(stored -> Response.ok(ArmJson.cast(stored.value().get(KEYS))).build())
            .orElseGet(() -> armNotFound("accounts/" + id.name()));
    }

    // ── Deployments ─────────────────────────────────────────────────────────

    private Response deployment(AzureRequest req, String method, ArmResourceId accountId, String name) {
        ArmResourceId id = ArmResourceId.parse(accountId.id() + "/deployments/" + name).orElseThrow();
        return switch (method) {
            case "PUT" -> createOrUpdateDeployment(req, accountId, id);
            case "GET" -> deployments.get(id)
                .map(stored -> Response.ok(stored.value()).build())
                .orElseGet(() -> armNotFound("deployments/" + name));
            case "DELETE" -> {
                deployments.delete(id);
                yield Response.ok().build();
            }
            default -> Response.status(405).build();
        };
    }

    /**
     * {@code Deployments_CreateOrUpdate}: 201 for a new deployment, 200 for an update. {@code currentCapacity} follows
     * {@code sku.capacity}, and {@code versionUpgradeOption} defaults as Azure fills it in. The account must exist.
     */
    private Response createOrUpdateDeployment(AzureRequest req, ArmResourceId accountId, ArmResourceId id) {
        if (accounts.get(accountId).isEmpty()) {
            return parentNotFound(id, accountId);
        }
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        ArmResourceStore.Written<Map<String, Object>> written = deployments.createOrUpdate(id,
            existing -> deploymentDocument(body, existing, id));
        LOG.infov("ARM: {0} deployment {1} on cognitive services account {2}",
            written.created() ? "created" : "updated", id.name(), accountId.name());
        return Response.status(written.created() ? 201 : 200).entity(written.stored().value()).build();
    }

    private static Map<String, Object> deploymentDocument(Map<String, Object> body,
                                                          Optional<Map<String, Object>> existing, ArmResourceId id) {
        Map<String, Object> previous = existing.orElse(Map.of());
        Map<String, Object> bodyProps = body.get("properties") instanceof Map<?, ?> map
            ? ArmJson.cast(map) : Map.of();
        Map<String, Object> sku = body.get("sku") instanceof Map<?, ?> map ? ArmJson.cast(map) : null;
        String now = Instant.now().toString();

        Map<String, Object> properties = new LinkedHashMap<>();
        copySettings(STORED_DEPLOYMENT_SETTINGS, bodyProps, properties);
        properties.putIfAbsent("versionUpgradeOption", DEFAULT_VERSION_UPGRADE);
        if (sku != null && sku.get("capacity") != null) {
            properties.put("currentCapacity", sku.get("capacity"));
        }
        properties.put("capabilities", Map.of());
        properties.put("provisioningState", "Succeeded");

        Map<String, Object> resource = new LinkedHashMap<>();
        resource.put("id", ArmJson.string(previous, "id", id.id()));
        resource.put("type", DEPLOYMENT_TYPE);
        resource.put("name", ArmJson.string(previous, "name", id.name()));
        if (sku != null) {
            resource.put("sku", sku);
        }
        if (body.get("tags") instanceof Map<?, ?> tags) {
            resource.put("tags", ArmJson.cast(tags));
        }
        resource.put("properties", properties);
        resource.put("systemData", Map.of(
            "createdAt", previous.get("systemData") instanceof Map<?, ?> data
                ? String.valueOf(data.get("createdAt")) : now,
            "lastModifiedAt", now));
        resource.put("etag", "\"" + UUID.randomUUID() + "\"");
        return resource;
    }

    private Response listDeployments(ArmResourceId accountId) {
        if (accounts.get(accountId).isEmpty()) {
            return armNotFound("accounts/" + accountId.name());
        }
        return Response.ok(Map.of("value", deployments.under(accountId).stream().map(Stored::value).toList()))
            .build();
    }

    // ── Deleted accounts ────────────────────────────────────────────────────

    /** Records an account just deleted, and removes its deployments. */
    private void softDelete(AzureRequest req, Stored<Map<String, Object>> deleted) {
        deployments.under(deleted.id()).forEach(stored -> deployments.delete(stored.id()));
        Map<String, Object> account = deleted.value();
        String name = String.valueOf(account.get("name"));
        Instant deletedAt = Instant.now().truncatedTo(ChronoUnit.SECONDS);

        Map<String, Object> properties = new LinkedHashMap<>(ArmJson.cast(account.get("properties")));
        properties.put("deletionDate", deletedAt.toString());
        properties.put("scheduledPurgeDate", deletedAt.plus(PURGE_AFTER_HOURS, ChronoUnit.HOURS).toString());

        Map<String, Object> document = new LinkedHashMap<>(account);
        document.put("id", deletedAccountId(cloud(req), deleted.id().subscriptionId(),
            String.valueOf(account.get("location")), deleted.id().resourceGroup(), name).id());
        document.put("type", DELETED_ACCOUNT_TYPE);
        document.put("properties", properties);
        deletedAccounts.put(document);
        LOG.infov("ARM: cognitive services account {0} is soft-deleted", name);
    }

    private static ArmResourceId deletedAccountId(CloudProfile cloud, String sub, String location, String rg,
                                                  String name) {
        String id = "/subscriptions/" + sub + "/providers/" + NAMESPACE + "/locations/"
            + CloudCatalog.normalizeLocation(cloud, location) + "/resourceGroups/" + rg + "/deletedAccounts/" + name;
        return ArmResourceId.parse(id).orElseThrow();
    }

    /** The deleted account of this account's name in its resource group, at whatever location it was in. */
    private Optional<Stored<Map<String, Object>>> deletedAccountNamed(ArmResourceId accountId) {
        return deletedAccounts.list(new ArmScope(accountId.subscriptionId(), null)).stream()
            .filter(stored -> accountId.name().equalsIgnoreCase(stored.id().name()))
            .filter(stored -> stored.id().id().toLowerCase(Locale.ROOT)
                .contains("/resourcegroups/" + accountId.resourceGroup().toLowerCase(Locale.ROOT) + "/"))
            .findFirst();
    }

    private Response listDeletedAccounts(String sub) {
        return Response.ok(Map.of("value", deletedAccounts.list(new ArmScope(sub, null)).stream()
            .map(stored -> deletedAccountResponse(stored.value())).toList())).build();
    }

    /** {@code DeletedAccounts_Purge}, answering the spec's 200. */
    private Response purge(ArmResourceId id) {
        if (deletedAccounts.delete(id).isEmpty()) {
            return armNotFound("deletedAccounts/" + id.name());
        }
        LOG.infov("ARM: purged deleted cognitive services account {0}", id.name());
        return Response.ok().build();
    }

    /** The PUT a restore amounts to: the deleted account, with what the request sets over it. */
    private static Map<String, Object> restoring(Map<String, Object> deleted, Map<String, Object> body) {
        Map<String, Object> merged = new LinkedHashMap<>(deleted);
        for (String key : List.of("location", "kind", "sku", "tags", "identity")) {
            if (body.get(key) != null) {
                merged.put(key, body.get(key));
            }
        }
        Map<String, Object> properties = new LinkedHashMap<>(ArmJson.cast(deleted.get("properties")));
        if (body.get("properties") instanceof Map<?, ?> requested) {
            properties.putAll(ArmJson.cast(requested));
        }
        properties.remove("restore");
        merged.put("properties", properties);
        return merged;
    }

    private static boolean isRestore(Map<String, Object> body) {
        return body.get("properties") instanceof Map<?, ?> properties
            && Boolean.TRUE.equals(properties.get("restore"));
    }

    // ── Responses ───────────────────────────────────────────────────────────

    private static Map<String, Object> accountResponse(Map<String, Object> document) {
        Map<String, Object> response = new LinkedHashMap<>(document);
        response.remove(KEYS);
        return response;
    }

    private static Map<String, Object> deletedAccountResponse(Map<String, Object> document) {
        return accountResponse(document);
    }

    private static Response list(ArmResourceStore<Map<String, Object>> store, ArmScope scope) {
        return Response.ok(Map.of("value", store.list(scope).stream()
            .map(stored -> accountResponse(stored.value())).toList())).build();
    }

    private static void copySettings(List<String> settings, Map<String, Object> from, Map<String, Object> to) {
        for (String setting : settings) {
            if (from.get(setting) != null) {
                to.put(setting, from.get(setting));
            }
        }
    }

    private static ArmResourceId accountId(String sub, String rg, String name) {
        return ArmResourceId.parse("/subscriptions/" + sub + "/resourceGroups/" + rg + "/providers/" + NAMESPACE
            + "/" + CognitiveServicesArmSurface.ACCOUNTS + "/" + name).orElseThrow();
    }

    private String hex(int bytes) {
        byte[] value = new byte[bytes];
        random.nextBytes(value);
        return HexFormat.of().formatHex(value);
    }

    // ── StoreIndexSource ────────────────────────────────────────────────────

    @Override
    public boolean indexEnabled() {
        return config.services().cognitiveServices().enabled();
    }

    /** Accounts only: deployments are child resources, which the generic listings leave out. */
    @Override
    public List<Map<String, Object>> indexEntries(ArmScope scope) {
        return accounts.list(scope).stream().map(stored -> ArmResources.indexEntry(stored.value())).toList();
    }

    @Override
    public void clear() {
        accounts.clear();
        deployments.clear();
        deletedAccounts.clear();
    }

    /** The cloud the request's subscription belongs to, as the routing filter resolved it; public without a scope. */
    private static CloudProfile cloud(AzureRequest req) {
        return req.scope() == null ? CloudCatalog.forNameOrPublic(CloudCatalog.PUBLIC_CLOUD) : req.scope().cloud();
    }

    private static Response parentNotFound(ArmResourceId id, ArmResourceId parent) {
        return ArmErrors.error(404, "ParentResourceNotFound", "Failed to perform the operation on resource(s) of"
            + " type '" + id.typePath() + "', because the parent resource '" + parent.id()
            + "' could not be found.");
    }

    private static Response armNotFound(String path) {
        return ArmErrors.notFound("Resource not found: " + path);
    }
}
