package io.floci.az.services.datafactory;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.arm.ArmErrors;
import io.floci.az.core.arm.ArmJson;
import io.floci.az.core.arm.ArmPaths;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.ArmResourceStore;
import io.floci.az.core.arm.ArmResources;
import io.floci.az.core.arm.ArmScope;
import io.floci.az.core.arm.GlobalNameSource.Claim;
import io.floci.az.core.arm.NameRule;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudProfile;
import io.floci.az.core.cloud.CloudSuffix;
import io.floci.az.services.datafactory.DataFactoryModels.Factory;
import io.floci.az.services.datafactory.DataFactoryModels.IntegrationRuntime;
import io.floci.az.services.datafactory.DataFactoryModels.ManagedVirtualNetwork;
import io.floci.az.services.managedidentity.ArmIdentities;
import io.floci.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The {@code Microsoft.DataFactory} management plane (api-version 2018-06-01): factories, their managed virtual
 * network and their integration runtimes. Answers follow what Azure was recorded to answer; a comment marks what no
 * recording covers.
 *
 * <p>Nothing runs behind it. A {@code Managed} runtime is online at once, and a {@code SelfHosted} one waits for a
 * node that never registers.
 */
@ApplicationScoped
public class DataFactoryArmService {

    private static final Logger LOG = Logger.getLogger(DataFactoryArmService.class);

    private static final String STORE = "datafactory";

    /** The spec's {@code factoryName} and {@code integrationRuntimeName}. */
    private static final NameRule NAME = new NameRule(3, 63, Pattern.compile("[A-Za-z0-9]+(?:-[A-Za-z0-9]+)*"),
            "InvalidName", "%s");

    private static final String DEFAULT_NETWORK = "default";
    private static final String RUNTIME_SEGMENT = "integrationruntimes";
    private static final String NETWORK_SEGMENT = "managedvirtualnetworks";

    /** The runtime versions Azure reported when it was recorded. */
    private static final String LATEST_RUNTIME_VERSION = "5.71.9776.1";
    private static final List<String> NEWER_RUNTIME_VERSIONS =
            List.of("5.9.7949.2", "5.9.7935.1", "5.9.7900.1", "5.9.7894.1", "5.9.7885.3");

    private static final int AUTH_KEY_BYTES = 32;

    /** Seven fraction digits, as .NET writes a time. */
    private static final DateTimeFormatter CREATE_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSSS'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);

    private final ArmResourceStore<Factory> factories;
    private final ArmResourceStore<IntegrationRuntime> runtimes;
    private final ArmResourceStore<ManagedVirtualNetwork> networks;
    private final ArmIdentities identities;
    /** Per instance, not static: a static one would be built into the native image with a fixed seed. */
    private final SecureRandom random = new SecureRandom();
    /** Held by every request, so a child is never written under a factory that is being deleted. */
    private final Object lock = new Object();

    @Inject
    public DataFactoryArmService(StorageFactory storageFactory, ArmIdentities identities) {
        this.factories = ArmResourceStore.create(storageFactory, STORE, DataFactoryModels.FACTORIES,
                Factory.class, Factory::id, key -> false);
        this.runtimes = ArmResourceStore.create(storageFactory, STORE, DataFactoryModels.INTEGRATION_RUNTIMES,
                IntegrationRuntime.class, IntegrationRuntime::id, key -> false);
        this.networks = ArmResourceStore.create(storageFactory, STORE, DataFactoryModels.MANAGED_VIRTUAL_NETWORKS,
                ManagedVirtualNetwork.class, ManagedVirtualNetwork::id, key -> false);
        this.identities = identities;
    }

    /** Serves one request under {@code /providers/Microsoft.DataFactory/}. */
    public Response handle(AzureRequest req) {
        try {
            synchronized (lock) {
                return route(req);
            }
        } catch (ArmJson.InvalidBodyException e) {
            return DataFactoryErrors.unreadable("The request body is not a JSON object.");
        }
    }

    private Response route(AzureRequest req) {
        String method = req.method().toUpperCase(Locale.ROOT);
        List<String> tail = segments(ArmPaths.afterProvider(withoutQuery(req.resourcePath()),
                DataFactoryArmSurface.NAMESPACE, ""));

        if (tail.size() == 3 && tail.getFirst().equalsIgnoreCase("locations")
                && tail.get(2).equalsIgnoreCase("configureFactoryRepo")) {
            return "POST".equals(method) ? configureFactoryRepo(req) : methodNotAllowed();
        }
        if (tail.isEmpty() || !tail.getFirst().equalsIgnoreCase("factories")) {
            return unknownPath(tail);
        }
        if (tail.size() == 1) {
            return "GET".equals(method) ? listFactories(req) : methodNotAllowed();
        }
        Optional<ArmResourceId> id = factoryId(req, tail.get(1));
        if (id.isEmpty()) {
            // Every factory lives in a resource group, so a path that names none addresses none.
            return ArmErrors.notFound("The Resource '" + DataFactoryModels.FACTORIES + "/" + tail.get(1)
                    + "' was not found.");
        }
        if (tail.size() == 2) {
            return switch (method) {
                case "PUT" -> putFactory(req, id.get());
                case "GET" -> factories.get(id.get()).map(stored -> ok(stored.value().toArmDetail()))
                        .orElseGet(() -> DataFactoryErrors.factoryNotFound(id.get()));
                case "PATCH" -> patchFactory(req, id.get());
                case "DELETE" -> deleteFactory(id.get());
                default -> methodNotAllowed();
            };
        }
        return switch (tail.get(2).toLowerCase(Locale.ROOT)) {
            case RUNTIME_SEGMENT -> routeRuntime(req, method, id.get(), tail);
            case NETWORK_SEGMENT -> routeNetwork(req, method, id.get(), tail);
            default -> unknownPath(tail);
        };
    }

    // ── Factories ────────────────────────────────────────────────────────────

    /**
     * {@code Factories_CreateOrUpdate}: {@code 200} for a new factory and for one that exists, whose properties and
     * tags are replaced by the ones sent. An identity the body leaves out stays; type {@code None} removes it. A
     * write that changes nothing keeps the ETag.
     */
    private Response putFactory(AzureRequest req, ArmResourceId id) {
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        Optional<Response> malformed = malformed(body);
        if (malformed.isPresent()) {
            return malformed.get();
        }
        String location = ArmJson.string(body, "location", "");
        if (location.isBlank()) {
            return ArmErrors.error(400, "LocationRequired",
                    "The location property is required for this definition.");
        }
        Optional<Factory> existing = factories.get(id).map(ArmResourceStore.Stored::value);
        if (existing.isPresent() && !sameLocation(req, existing.get().location(), location)) {
            return ArmErrors.error(409, "InvalidResourceLocation", "The resource '" + id.name()
                    + "' already exists in location '" + existing.get().location() + "' in resource group '"
                    + id.resourceGroup() + "'. A resource with the same name cannot be created in location '"
                    + location + "'. Please select a new resource name.");
        }
        Optional<Response> unbound = FactoryProperties.unbound(body);
        if (unbound.isPresent()) {
            return unbound.get();
        }
        if (!NAME.accepts(id.name())) {
            return DataFactoryErrors.invalidName(id.name());
        }
        Map<String, Object> properties = FactoryProperties.withoutEmptyRepo(FactoryProperties.writable(body));
        Optional<Response> invalid = FactoryProperties.invalid(properties);
        if (invalid.isPresent()) {
            return invalid.get();
        }
        if (failsIfMatch(req, existing.map(Factory::etag))) {
            return DataFactoryErrors.etagConflict(id.name());
        }
        if (existing.isPresent() && existing.get().properties().containsKey(FactoryProperties.ENCRYPTION)
                && !properties.containsKey(FactoryProperties.ENCRYPTION)) {
            return DataFactoryErrors.encryptionRemoved();
        }
        Factory base = existing.orElseGet(() -> new Factory(id.id(), id.name(), location, null, Map.of(), Map.of(),
                now(), newEtag()));
        Map<String, Object> tags = body.get("tags") != null ? ArmJson.cast(body.get("tags"))
                : existing.isPresent() ? null : Map.of();
        Factory sent = new Factory(base.id(), base.name(), base.location(), identity(req, body, base), tags,
                properties, base.createTime(), base.etag());
        Factory stored = store(base, sent);
        LOG.infov("ARM: {0} data factory {1}", existing.isPresent() ? "updated" : "created", stored.id());
        return ok(stored.toArm());
    }

    /** {@code Factories_Update}: the tags, the identity and each property the body carries replace the stored ones. */
    private Response patchFactory(AzureRequest req, ArmResourceId id) {
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        Optional<Response> malformed = malformed(body);
        if (malformed.isPresent()) {
            return malformed.get();
        }
        Optional<Factory> existing = factories.get(id).map(ArmResourceStore.Stored::value);
        if (existing.isEmpty()) {
            return DataFactoryErrors.factoryNotFound(id);
        }
        Optional<Response> unbound = FactoryProperties.unbound(body);
        if (unbound.isPresent()) {
            return unbound.get();
        }
        Map<String, Object> sentProperties = FactoryProperties.writable(body);
        Optional<Response> invalid = FactoryProperties.invalid(sentProperties);
        if (invalid.isPresent()) {
            return invalid.get();
        }
        if (failsIfMatch(req, existing.map(Factory::etag))) {
            return DataFactoryErrors.etagConflict(id.name());
        }
        Factory base = existing.get();
        Map<String, Object> properties = new LinkedHashMap<>(base.properties());
        properties.putAll(sentProperties);
        // Inferred: an empty repository configuration removes the stored one. Azure wrote the factory for it, and
        // answered none.
        FactoryProperties.withoutEmptyRepo(properties);
        Factory sent = new Factory(base.id(), base.name(), base.location(), identity(req, body, base),
                body.get("tags") != null ? ArmJson.cast(body.get("tags")) : base.tags(), properties,
                base.createTime(), base.etag());
        return ok(store(base, sent).toArm());
    }

    /** {@code Factories_Delete}: {@code 200}, or {@code 204} when there is none. Its children go with it. */
    private Response deleteFactory(ArmResourceId id) {
        Optional<ArmResourceStore.Stored<Factory>> removed = factories.delete(id);
        if (removed.isEmpty()) {
            return Response.noContent().build();
        }
        runtimes.under(id).forEach(runtime -> runtimes.delete(runtime.id()));
        networks.under(id).forEach(network -> networks.delete(network.id()));
        LOG.infov("ARM: deleted data factory {0}", removed.get().value().id());
        return Response.ok().build();
    }

    /** The factories of the request's subscription, or of its resource group when it names one. */
    private Response listFactories(AzureRequest req) {
        return list(scope(req).map(scope -> factories.list(scope).stream()
                .map(stored -> stored.value().toArm()).toList()).orElse(List.of()));
    }

    /**
     * {@code Factories_ConfigureFactoryRepo}: stores the Git repository settings on the factory the body names,
     * without looking for the repository.
     */
    private Response configureFactoryRepo(AzureRequest req) {
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        Object repo = body.get(FactoryProperties.REPO_CONFIGURATION);
        Optional<Response> unbound = FactoryProperties.unboundRepo(repo);
        if (unbound.isPresent()) {
            return unbound.get();
        }
        Optional<ArmResourceId> id = ArmResourceId.parse(ArmJson.string(body, "factoryResourceId", ""))
                .filter(parsed -> DataFactoryModels.FACTORIES.equalsIgnoreCase(parsed.typePath())
                        && parsed.name() != null);
        if (id.isEmpty()) {
            return DataFactoryErrors.error(400, "InvalidParameterValue",
                    "Invalid value provided for Parameter 'factoryResourceId'");
        }
        // Not recorded: a factory of another subscription than the path's is treated as missing.
        Optional<Factory> existing = id.filter(parsed -> req.scope() != null
                        && parsed.subscriptionId() != null
                        && parsed.subscriptionId().equalsIgnoreCase(req.scope().subscriptionId()))
                .flatMap(factories::get).map(ArmResourceStore.Stored::value);
        if (existing.isEmpty()) {
            return DataFactoryErrors.error(404, "DataFactoryNotFound", "Data factory not found.");
        }
        Map<String, Object> properties = new LinkedHashMap<>(existing.get().properties());
        if (repo == null) {
            properties.remove(FactoryProperties.REPO_CONFIGURATION);
        } else {
            Optional<Response> invalid = FactoryProperties.invalidRepo(ArmJson.cast(repo));
            if (invalid.isPresent()) {
                return invalid.get();
            }
            properties.put(FactoryProperties.REPO_CONFIGURATION, repo);
        }
        return ok(store(existing.get(), existing.get().withProperties(properties)).toArm());
    }

    /** Writes {@code changed} with a new ETag, or with the one it has when it is what {@code base} holds. */
    private Factory store(Factory base, Factory changed) {
        Factory written = changed.sameConfiguration(base) ? changed : changed.withEtag(newEtag());
        return factories.put(written).value();
    }

    private Map<String, Object> identity(AzureRequest req, Map<String, Object> body, Factory base) {
        return body.get("identity") == null ? base.identity()
                : identities.resolve(body.get("identity"), base.identity(), req.scope());
    }

    /** What ARM refuses before it hands a factory to Data Factory: a section that is not of its type. */
    private static Optional<Response> malformed(Map<String, Object> body) {
        for (String section : List.of("properties", "tags")) {
            Object value = body.get(section);
            if (value != null && !(value instanceof Map<?, ?>)) {
                return Optional.of(DataFactoryErrors.unreadable("Error converting value " + value + ". Path '"
                        + section + "'."));
            }
        }
        return ArmIdentities.malformed(body.get("identity"), "a data factory").map(DataFactoryErrors::unreadable);
    }

    // ── Integration runtimes ─────────────────────────────────────────────────

    private Response routeRuntime(AzureRequest req, String method, ArmResourceId factoryId, List<String> tail) {
        Optional<Factory> factory = factories.get(factoryId).map(ArmResourceStore.Stored::value);
        if (factory.isEmpty()) {
            return DataFactoryErrors.parentNotFound(factoryId, armOperation(method));
        }
        if (tail.size() == 3) {
            return "GET".equals(method) ? list(runtimes.under(factoryId).stream()
                    .map(stored -> runtimeBody(factory.get(), stored.value(), stored.value().name())).toList())
                    : methodNotAllowed();
        }
        String name = tail.get(3);
        ArmResourceId id = childId(factory.get(), "integrationRuntimes", name);
        Optional<IntegrationRuntime> runtime = runtimes.get(id).map(ArmResourceStore.Stored::value);
        if (tail.size() == 4) {
            return switch (method) {
                case "PUT" -> putRuntime(req, factory.get(), id, runtime);
                case "GET" -> runtime.map(found -> ok(runtimeBody(factory.get(), found, name)))
                        .orElseGet(() -> runtimeNotFound(factory.get(), name));
                case "PATCH" -> runtime.map(found -> patchRuntime(req, factory.get(), found, name))
                        .orElseGet(() -> runtimeNotFound(factory.get(), name));
                case "DELETE" -> runtimes.delete(id).isPresent() ? Response.ok().build()
                        : Response.noContent().build();
                default -> methodNotAllowed();
            };
        }
        if (tail.size() != 5) {
            return unknownPath(tail);
        }
        String action = tail.get(4).toLowerCase(Locale.ROOT);
        if (!List.of("getstatus", "listauthkeys", "regenerateauthkey").contains(action)) {
            return unknownPath(tail);
        }
        if (!"POST".equals(method)) {
            return methodNotAllowed();
        }
        if (runtime.isEmpty()) {
            return runtimeNotFound(factory.get(), name);
        }
        if ("getstatus".equals(action)) {
            return ok(status(req, factory.get(), runtime.get()));
        }
        if (!DataFactoryModels.SELF_HOSTED.equals(runtime.get().type())) {
            // Only a self-hosted runtime has keys; the others answer both actions this way.
            return methodNotAllowed();
        }
        return "listauthkeys".equals(action) ? ok(authKeys(req, factory.get(), runtime.get()))
                : regenerateAuthKey(req, factory.get(), runtime.get());
    }

    /**
     * {@code IntegrationRuntimes_CreateOrUpdate}: stores the properties as sent. Azure checks the type, that it does
     * not change, and that a managed virtual network the runtime names exists, whose id it adds to the reference.
     * Compute sizes and locations pass, and so does any {@code If-Match}, although the spec has that header.
     */
    private Response putRuntime(AzureRequest req, Factory factory, ArmResourceId id,
                                Optional<IntegrationRuntime> existing) {
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        if (!NAME.accepts(id.name())) {
            return DataFactoryErrors.invalidName(id.name());
        }
        if (!(body.get("properties") instanceof Map<?, ?>)) {
            return DataFactoryErrors.error(400, "MissingRequiredProperty",
                    "Missing required property 'properties' on entity");
        }
        Map<String, Object> properties = new LinkedHashMap<>(ArmJson.cast(body.get("properties")));
        Object type = properties.get("type");
        if (!DataFactoryModels.MANAGED.equals(type) && !DataFactoryModels.SELF_HOSTED.equals(type)) {
            return DataFactoryErrors.error(400, "InvalidParameter", "Parameter type is not valid.");
        }
        if (existing.isPresent() && !existing.get().type().equals(type)) {
            return DataFactoryErrors.error(409, "DataFactoryPropertyUpdateNotSupported",
                    "Updating property type is not supported.");
        }
        if (properties.get("managedVirtualNetwork") instanceof Map<?, ?> reference) {
            String name = String.valueOf(reference.get("referenceName"));
            Optional<ManagedVirtualNetwork> network = networks.under(ArmResourceId.parse(factory.id()).orElseThrow())
                    .stream().map(ArmResourceStore.Stored::value)
                    .filter(stored -> stored.name().equalsIgnoreCase(name)).findFirst();
            if (network.isEmpty()) {
                return DataFactoryErrors.error(400, "ManagedVNetReferencedNotExist", "Invalid reference to the managed "
                        + "Virtual Network '" + name + "'. The managed Virtual Network does not exist.");
            }
            Map<String, Object> resolved = new LinkedHashMap<>(ArmJson.cast(reference));
            resolved.put("id", network.get().vNetId());
            properties.put("managedVirtualNetwork", resolved);
        }
        IntegrationRuntime runtime = existing.map(found -> found.withProperties(properties, newEtag()))
                .orElseGet(() -> new IntegrationRuntime(id.id(), id.name(), properties, newEtag(), now(),
                        UUID.randomUUID().toString(), newAuthKey(), newAuthKey(), UUID.randomUUID().toString(),
                        "On", null));
        runtimes.put(runtime);
        return ok(runtimeBody(factory, runtime, id.name()));
    }

    /**
     * {@code IntegrationRuntimes_Update}: sets when a self-hosted runtime updates itself. The resource and its ETag
     * stay as they are; {@code getStatus} answers the new values. The SDKs send {@code updateDelayOffset} as a
     * JSON string inside the string, quotes included, and Azure answers it without them.
     */
    private Response patchRuntime(AzureRequest req, Factory factory, IntegrationRuntime runtime, String name) {
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        IntegrationRuntime updated = runtime.withUpdateSchedule(
                body.get("autoUpdate") instanceof String autoUpdate ? autoUpdate : runtime.autoUpdate(),
                body.get("updateDelayOffset") instanceof String offset ? offset.replace("\"", "")
                        : runtime.updateDelayOffset());
        runtimes.put(updated);
        return ok(runtimeBody(factory, updated, name));
    }

    /** {@code IntegrationRuntimes_RegenerateAuthKey}: replaces the named key and answers that one alone. */
    private Response regenerateAuthKey(AzureRequest req, Factory factory, IntegrationRuntime runtime) {
        String keyName = ArmJson.string(ArmJson.parseBodyStrict(req), "keyName", "");
        boolean first = "authKey1".equals(keyName);
        if (!first && !"authKey2".equals(keyName)) {
            return DataFactoryErrors.error(400, "ArgumentInvalid", "Argument RegenerateAuthKeyParameters has an "
                    + "invalid value " + keyName + ".", childWireId(factory, RUNTIME_SEGMENT, runtime.name()));
        }
        IntegrationRuntime updated = first ? runtime.withAuthKeys(newAuthKey(), runtime.authKey2())
                : runtime.withAuthKeys(runtime.authKey1(), newAuthKey());
        runtimes.put(updated);
        return ok(Map.of(keyName, authKeys(req, factory, updated).get(keyName)));
    }

    /**
     * {@code IntegrationRuntimes_GetStatus}. A self-hosted runtime has no node, so it needs registration. Azure gives
     * its region as a short code of its own ({@code eu2} for {@code eastus2}); with no source for the others, the
     * location stands in.
     */
    private static Map<String, Object> status(AzureRequest req, Factory factory, IntegrationRuntime runtime) {
        Map<String, Object> properties = new LinkedHashMap<>();
        if (!DataFactoryModels.SELF_HOSTED.equals(runtime.type())) {
            properties.put("state", "Online");
            properties.put("type", runtime.type());
            return Map.of("properties", properties);
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("serviceRegion", CloudCatalog.normalizeLocation(cloud(req), factory.location()));
        details.put("autoUpdate", runtime.autoUpdate());
        if (runtime.updateDelayOffset() != null) {
            details.put("updateDelayOffset", runtime.updateDelayOffset());
        }
        details.put("internalChannelEncryption", "NotSet");
        details.put("taskQueueId", runtime.taskQueueId());
        details.put("nodes", List.of());
        details.put("serviceUrls", List.of(host(req, factory)));
        details.put("links", List.of());
        details.put("versionStatus", "None");
        details.put("capabilities", Map.of());
        details.put("latestVersion", LATEST_RUNTIME_VERSION);
        details.put("newerVersions", NEWER_RUNTIME_VERSIONS);
        details.put("selfContainedInteractiveAuthoringEnabled",
                Boolean.TRUE.equals(ArmJson.cast(runtime.properties().get("typeProperties"))
                        .get("selfContainedInteractiveAuthoringEnabled")));
        details.put("createTime", runtime.createTime());
        properties.put("dataFactoryName", factory.name());
        properties.put("state", "NeedRegistration");
        properties.put("type", runtime.type());
        properties.put("typeProperties", details);
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("name", runtime.name());
        status.put("properties", properties);
        return status;
    }

    /**
     * Both keys, in the form of Azure's: {@code IR@{id}@{factory}@ServiceEndpoint={host}@{secret}}, the secret being
     * 32 bytes in Base64, as the az CLI's own test recording of {@code listAuthKeys} shows them.
     */
    private static Map<String, Object> authKeys(AzureRequest req, Factory factory, IntegrationRuntime runtime) {
        String prefix = "IR@" + runtime.keyId() + "@" + factory.name() + "@ServiceEndpoint=" + host(req, factory) + "@";
        Map<String, Object> keys = new LinkedHashMap<>();
        keys.put("authKey1", prefix + runtime.authKey1());
        keys.put("authKey2", prefix + runtime.authKey2());
        return keys;
    }

    private String newAuthKey() {
        byte[] secret = new byte[AUTH_KEY_BYTES];
        random.nextBytes(secret);
        return Base64.getEncoder().encodeToString(secret);
    }

    /** The runtime under {@code name}, which Azure answers in the casing of the request. */
    private static Map<String, Object> runtimeBody(Factory factory, IntegrationRuntime runtime, String name) {
        return DataFactoryModels.childBody(childWireId(factory, RUNTIME_SEGMENT, name), name,
                DataFactoryModels.FACTORIES + "/" + RUNTIME_SEGMENT, runtime.properties(), runtime.etag());
    }

    private static Response runtimeNotFound(Factory factory, String name) {
        return DataFactoryErrors.childNotFound(childWireId(factory, RUNTIME_SEGMENT, name));
    }

    // ── Managed virtual networks ─────────────────────────────────────────────

    private Response routeNetwork(AzureRequest req, String method, ArmResourceId factoryId, List<String> tail) {
        Optional<Factory> factory = factories.get(factoryId).map(ArmResourceStore.Stored::value);
        if (factory.isEmpty()) {
            return DataFactoryErrors.factoryNotFound(factoryId);
        }
        if (tail.size() == 3) {
            return "GET".equals(method) ? list(networks.under(factoryId).stream()
                    .map(stored -> networkBody(factory.get(), stored.value())).toList()) : methodNotAllowed();
        }
        if (tail.size() != 4) {
            return unknownPath(tail);
        }
        String name = tail.get(3);
        ArmResourceId id = childId(factory.get(), "managedVirtualNetworks", name);
        return switch (method) {
            case "PUT" -> putNetwork(req, factory.get(), id);
            case "GET" -> networks.get(id).map(stored -> ok(networkBody(factory.get(), stored.value())))
                    .orElseGet(() -> DataFactoryErrors.childNotFound(
                            childWireId(factory.get(), NETWORK_SEGMENT, name)));
            // The spec has no delete, but Azure serves one.
            case "DELETE" -> networks.delete(id).isPresent() ? Response.ok().build() : Response.noContent().build();
            default -> methodNotAllowed();
        };
    }

    private Response putNetwork(AzureRequest req, Factory factory, ArmResourceId id) {
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        if (!DEFAULT_NETWORK.equals(id.name())) {
            return DataFactoryErrors.error(400, "InvalidMVNetName", "Managed virtual network name must be 'default'.");
        }
        if (!(body.get("properties") instanceof Map<?, ?>)) {
            return DataFactoryErrors.error(400, "InvalidResourceRequest", "Invalid resource request. Resource type: "
                    + "'ManagedVirtualNetwork', Resource name: '" + id.name() + "' 'Error: Invalid payload'.");
        }
        Optional<ManagedVirtualNetwork> existing = networks.get(id).map(ArmResourceStore.Stored::value);
        if (failsIfMatch(req, existing.map(ManagedVirtualNetwork::etag))) {
            return DataFactoryErrors.childEtagConflict(id.name(), childWireId(factory, NETWORK_SEGMENT, id.name()));
        }
        ManagedVirtualNetwork network = new ManagedVirtualNetwork(id.id(), id.name(),
                existing.map(ManagedVirtualNetwork::vNetId).orElseGet(() -> UUID.randomUUID().toString()),
                factory.name(), newEtag());
        networks.put(network);
        return ok(networkBody(factory, network));
    }

    private static Map<String, Object> networkBody(Factory factory, ManagedVirtualNetwork network) {
        return DataFactoryModels.childBody(childWireId(factory, NETWORK_SEGMENT, network.name()), network.name(),
                DataFactoryModels.FACTORIES + "/" + NETWORK_SEGMENT, network.properties(), network.etag());
    }

    // ── Index, global names, reset ───────────────────────────────────────────

    /** The generic {@code /resources} entries of the factories in {@code scope}. */
    public List<Map<String, Object>> indexEntries(ArmScope scope) {
        return factories.list(scope).stream().map(stored -> ArmResources.indexEntry(stored.value().toArm())).toList();
    }

    public List<Claim> globalNames() {
        return factories.all().stream()
                .map(stored -> new Claim(CloudSuffix.DATAFACTORY, stored.id().name(), stored.id()))
                .toList();
    }

    /** Whether {@code owner} is a stored factory named {@code name}. */
    public boolean holds(String name, ArmResourceId owner) {
        return factories.get(owner).filter(stored -> name.equalsIgnoreCase(stored.id().name())).isPresent();
    }

    public void clear() {
        synchronized (lock) {
            runtimes.clear();
            networks.clear();
            factories.clear();
        }
    }

    // ── ETags, times, locations ──────────────────────────────────────────────

    /** An ETag in the shape of Azure's, whose last group starts with the time in seconds. */
    private String newEtag() {
        return String.format(Locale.ROOT, "%08x-0000-0200-0000-%08x0000", random.nextInt(),
                Instant.now().getEpochSecond());
    }

    /**
     * Whether an {@code If-Match} rules the write out: it names an ETag other than the stored one. {@code *} passes.
     * For a resource that does not exist, any named ETag fails, which is not recorded.
     */
    private static boolean failsIfMatch(AzureRequest req, Optional<String> etag) {
        String ifMatch = req.headers() == null ? null : req.headers().getHeaderString("If-Match");
        if (ifMatch == null || ifMatch.isBlank() || "*".equals(ifMatch.trim())) {
            return false;
        }
        return !etag.equals(Optional.of(ifMatch.trim().replace("\"", "")));
    }

    private static String now() {
        return CREATE_TIME.format(Instant.now());
    }

    private static boolean sameLocation(AzureRequest req, String stored, String sent) {
        CloudProfile cloud = cloud(req);
        return CloudCatalog.normalizeLocation(cloud, stored)
                .equalsIgnoreCase(CloudCatalog.normalizeLocation(cloud, sent));
    }

    /** The factory's own host, {@code {factory}.{location}.datafactory.azure.net}. */
    private static String host(AzureRequest req, Factory factory) {
        CloudProfile cloud = cloud(req);
        String suffix = cloud.suffix(CloudSuffix.DATAFACTORY)
                .or(() -> CloudCatalog.forNameOrPublic(CloudCatalog.PUBLIC_CLOUD).suffix(CloudSuffix.DATAFACTORY))
                .orElseThrow();
        return factory.name().toLowerCase(Locale.ROOT) + "."
                + CloudCatalog.normalizeLocation(cloud, factory.location()) + "." + suffix;
    }

    private static CloudProfile cloud(AzureRequest req) {
        return req.scope() == null ? CloudCatalog.forNameOrPublic(CloudCatalog.PUBLIC_CLOUD) : req.scope().cloud();
    }

    // ── Paths ────────────────────────────────────────────────────────────────

    private static Optional<ArmScope> scope(AzureRequest req) {
        if (req.scope() == null || req.scope().subscriptionId() == null) {
            return Optional.empty();
        }
        return Optional.of(new ArmScope(req.scope().subscriptionId(), req.scope().resourceGroup()));
    }

    /** The id of the factory {@code name}, spelled as Azure spells the type; empty without a resource group. */
    private static Optional<ArmResourceId> factoryId(AzureRequest req, String name) {
        return scope(req)
                .filter(scope -> scope.resourceGroup() != null)
                .flatMap(scope -> ArmResourceId.parse("/subscriptions/" + scope.subscription() + "/resourceGroups/"
                        + scope.resourceGroup() + "/providers/" + DataFactoryModels.FACTORIES + "/" + name));
    }

    private static ArmResourceId childId(Factory factory, String segment, String name) {
        return ArmResourceId.parse(childWireId(factory, segment, name)).orElseThrow();
    }

    private static String childWireId(Factory factory, String segment, String name) {
        return factory.id() + "/" + segment + "/" + name;
    }

    /** ARM's word for a request in its errors. Only {@code read} and {@code write} are recorded. */
    private static String armOperation(String method) {
        return switch (method) {
            case "GET" -> "read";
            case "DELETE" -> "delete";
            case "POST" -> "action";
            default -> "write";
        };
    }

    private static List<String> segments(String tail) {
        List<String> segments = new ArrayList<>();
        for (String segment : tail.split("/")) {
            if (!segment.isEmpty()) {
                segments.add(segment);
            }
        }
        return segments;
    }

    private static String withoutQuery(String path) {
        int query = path.indexOf('?');
        return query < 0 ? path : path.substring(0, query);
    }

    // ── Responses ────────────────────────────────────────────────────────────

    private static Response ok(Object body) {
        return Response.ok(body).type("application/json").build();
    }

    private static Response list(List<Map<String, Object>> value) {
        return ok(Map.of("value", value));
    }

    private static Response unknownPath(List<String> tail) {
        return ArmErrors.notFound("Unknown Microsoft.DataFactory path: " + String.join("/", tail));
    }

    private static Response methodNotAllowed() {
        return Response.status(405).build();
    }
}
