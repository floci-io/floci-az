package io.floci.az.services.eventhub;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.RequestUrls;
import io.floci.az.core.arm.ArmErrors;
import io.floci.az.core.arm.ArmJson;
import io.floci.az.core.arm.ArmPaths;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.ArmResourceStore;
import io.floci.az.core.arm.ArmResources;
import io.floci.az.core.arm.ArmScope;
import io.floci.az.core.arm.GlobalNameRegistry;
import io.floci.az.core.arm.GlobalNameSource;
import io.floci.az.core.arm.StoreIndexSource;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudDefaults;
import io.floci.az.core.cloud.CloudProfile;
import io.floci.az.core.cloud.CloudSuffix;
import io.floci.az.services.eventhub.ArtemisConfigGenerator.EntitySpec;
import io.floci.az.services.eventhub.EventHubArmModels.AuthorizationRule;
import io.floci.az.services.eventhub.EventHubArmModels.ConsumerGroup;
import io.floci.az.services.eventhub.EventHubArmModels.EventHub;
import io.floci.az.services.eventhub.EventHubArmModels.Namespace;
import io.floci.az.services.eventhub.EventHubArmModels.NetworkRuleSet;
import io.floci.az.services.eventhub.EventHubNamespaceManager.NamespaceState;
import io.floci.az.services.managedidentity.ArmIdentities;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.net.URI;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.IntStream;

/**
 * The {@code Microsoft.EventHub} management plane: namespaces with their network rule set, event hubs with their
 * consumer groups, and the shared access authorization rules of both.
 *
 * <pre>
 *   PUT/GET/PATCH/DELETE .../namespaces/{ns}                    GET .../namespaces (resource group or subscription)
 *   PUT/GET/DELETE       .../namespaces/{ns}/authorizationRules/{rule}   GET .../authorizationRules
 *   POST                 .../authorizationRules/{rule}/listKeys | regenerateKeys
 *   PUT/GET              .../namespaces/{ns}/networkRuleSets/default     GET .../networkRuleSets
 *   PUT/GET/DELETE       .../namespaces/{ns}/eventhubs/{hub}             GET .../eventhubs
 *   PUT/GET/DELETE       .../eventhubs/{hub}/consumergroups/{group}      GET .../consumergroups
 *   PUT/GET/DELETE       .../eventhubs/{hub}/authorizationRules/{rule}   GET .../authorizationRules, POST as above
 *   POST                 /subscriptions/{sub}/providers/Microsoft.EventHub/checkNameAvailability
 * </pre>
 *
 * <p>Shapes follow the resource-manager spec at 2024-01-01, which azurerm 4.x calls. azurerm 3.x calls
 * 2022-01-01-preview for namespaces and 2021-11-01 for network rule sets and authorization rules; what it sends and
 * reads is the same in those versions. How floci-az departs from Azure:
 * <ul>
 *   <li>A namespace PUT and DELETE are long-running in Azure. floci-az finishes the write before answering, so the
 *       body already reads {@code Succeeded} and no polling header is sent.</li>
 *   <li>An ARM namespace is the broker namespace of the same name, as {@code PUT /{account}-eventhub/namespaces/{ns}}
 *       starts it: the PUT starts its broker (a mocked one when Event Hubs is mocked). The broker holds the event hubs
 *       {@code floci-az.services.event-hub.entities} configures, which ARM does not list, and the ones created here,
 *       which replace a configured one of the same name in any casing. The configured one is back, without events, once
 *       the ARM one is deleted.</li>
 *   <li>A write to an event hub or a consumer group changes the running broker before it is stored, so a client can use
 *       the hub as soon as the PUT answers, and a write the broker refused leaves nothing behind.</li>
 *   <li>A hub's {@code status} and {@code captureDescription} are stored and answered; the broker takes and delivers
 *       events whatever the status, and captures none. A compacted hub keeps every event.</li>
 *   <li>The connection strings name the broker's AMQP endpoint, not {@code {ns}.servicebus.windows.net}, and carry
 *       {@code UseDevelopmentEmulator=true}, which is how the SDKs connect to floci-az. Keys are not checked.</li>
 *   <li>{@code properties.encryption} (customer-managed keys) is stored and answered as sent; no key is used.</li>
 * </ul>
 */
@ApplicationScoped
public class EventHubArmService implements StoreIndexSource, GlobalNameSource, Resettable {

    private static final Logger LOG = Logger.getLogger(EventHubArmService.class);

    private static final String STORE = "eventhub";
    private static final String PROVIDER = EventHubArmSurface.NAMESPACE + "/";

    /** The {@code type} each resource answers with, spelled as Azure spells it. */
    private static final String NAMESPACE_TYPE = PROVIDER + "Namespaces";
    private static final String NAMESPACE_RULE_TYPE = NAMESPACE_TYPE + "/AuthorizationRules";
    private static final String NETWORK_RULE_SET_TYPE = NAMESPACE_TYPE + "/NetworkRuleSets";
    private static final String EVENT_HUB_TYPE = PROVIDER + "namespaces/eventhubs";
    private static final String CONSUMER_GROUP_TYPE = EVENT_HUB_TYPE + "/consumergroups";
    private static final String EVENT_HUB_RULE_TYPE = EVENT_HUB_TYPE + "/authorizationrules";

    private static final String ROOT_RULE = "RootManageSharedAccessKey";
    private static final String NETWORK_RULE_SET = "default";
    private static final List<String> ALL_RIGHTS = List.of("Listen", "Send", "Manage");
    private static final List<String> SKUS = List.of("Basic", "Standard", "Premium");

    private static final Set<String> NAMESPACE_READ_ONLY = Set.of("provisioningState", "status", "createdAt",
            "updatedAt", "serviceBusEndpoint", "metricId");
    private static final int KEY_BYTES = 32;

    /** The kinds served under a namespace, lower case. */
    private static final Set<String> CHILD_KINDS = Set.of("namespaces/authorizationrules", "namespaces/networkrulesets",
            "namespaces/eventhubs", "namespaces/eventhubs/consumergroups", "namespaces/eventhubs/authorizationrules");

    /** The consumer group every event hub is created with. */
    private static final String DEFAULT_CONSUMER_GROUP = "$Default";
    private static final String DELETE_POLICY = "Delete";
    private static final String COMPACT_POLICY = "Compact";
    /** What a PUT with an empty body creates, as Azure answers it. */
    private static final int DEFAULT_PARTITIONS = 4;
    private static final long DEFAULT_RETENTION_HOURS = 168;
    private static final long HOURS_PER_DAY = 24;
    /** How long the broker keeps the events of a compacted hub, which has no retention time: a century. */
    private static final Duration COMPACTED_RETENTION = Duration.ofDays(36_500);
    /** The {@code EntityStatus} values a client sets; the others describe a transition Azure is making. */
    private static final List<String> STATUSES = List.of("Active", "Disabled", "SendDisabled", "ReceiveDisabled");

    /**
     * What an event hub may have in a namespace of a tier, from the quotas Azure documents for Event Hubs.
     *
     * @param partitions     the most partitions
     * @param retentionHours the longest retention
     * @param consumerGroups the most consumer groups, {@code $Default} counted
     */
    private record Quota(int partitions, long retentionHours, int consumerGroups) {
    }

    private static final Map<String, Quota> QUOTAS = Map.of(
            "Basic", new Quota(32, 24, 1),
            "Standard", new Quota(32, 7 * HOURS_PER_DAY, 20),
            "Premium", new Quota(100, 90 * HOURS_PER_DAY, 100));

    private final EmulatorConfig config;
    private final GlobalNameRegistry names;
    private final CloudDefaults defaults;
    private final EventHubNamespaceManager brokers;
    private final ArmResourceStore<Namespace> namespaces;
    private final ArmResourceStore<AuthorizationRule> namespaceRules;
    private final ArmResourceStore<NetworkRuleSet> networkRuleSets;
    private final ArmResourceStore<EventHub> eventHubs;
    private final ArmResourceStore<ConsumerGroup> consumerGroups;
    private final ArmResourceStore<AuthorizationRule> eventHubRules;
    /**
     * One lock per namespace id, held while the namespace's event hubs, consumer groups or broker change: what is
     * stored and what the broker holds are two writes, and another request between them would leave them different.
     */
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();
    /**
     * By namespace id, the broker that was given the stored event hubs. A broker started since then, which has another
     * state, was not; while it is the running one a request need not take the lock, or wait for a write that holds it.
     */
    private final ConcurrentHashMap<String, NamespaceState> supplied = new ConcurrentHashMap<>();
    /** Per instance, not static: a static one would be built into the native image with a fixed seed. */
    private final SecureRandom random = new SecureRandom();

    private final ArmIdentities identities;

    @Inject
    public EventHubArmService(EmulatorConfig config, StorageFactory storageFactory, GlobalNameRegistry names,
                              CloudDefaults defaults, EventHubNamespaceManager brokers, ArmIdentities identities) {
        this.config = config;
        this.identities = identities;
        this.names = names;
        this.defaults = defaults;
        this.brokers = brokers;
        this.namespaces = store(storageFactory, EventHubArmSurface.NAMESPACES, Namespace.class, Namespace::id);
        this.namespaceRules = store(storageFactory, EventHubArmSurface.NAMESPACE_RULES, AuthorizationRule.class,
                AuthorizationRule::id);
        this.networkRuleSets = store(storageFactory, EventHubArmSurface.NETWORK_RULE_SETS, NetworkRuleSet.class,
                NetworkRuleSet::id);
        this.eventHubs = store(storageFactory, EventHubArmSurface.EVENT_HUBS, EventHub.class, EventHub::id);
        this.consumerGroups = store(storageFactory, EventHubArmSurface.CONSUMER_GROUPS, ConsumerGroup.class,
                ConsumerGroup::id);
        this.eventHubRules = store(storageFactory, EventHubArmSurface.EVENT_HUB_RULES, AuthorizationRule.class,
                AuthorizationRule::id);
    }

    private static <T> ArmResourceStore<T> store(StorageFactory factory, String typePath, Class<T> type,
                                                 Function<T, String> idOf) {
        return ArmResourceStore.create(factory, STORE, PROVIDER + typePath, type, idOf, key -> false);
    }

    /** Serves one request under {@code /providers/Microsoft.EventHub/}. */
    public Response handle(AzureRequest req) {
        try {
            return route(req);
        } catch (ArmJson.InvalidBodyException e) {
            return invalid("The request content was invalid and could not be deserialized.");
        } catch (Invalid e) {
            return invalid(e.getMessage());
        } catch (Refused refusal) {
            return refusal.response();
        }
    }

    // ── Routing ──────────────────────────────────────────────────────────────

    private Response route(AzureRequest req) {
        String path = withoutQuery(req.resourcePath());
        String method = req.method().toUpperCase(Locale.ROOT);
        List<String> tail = segments(ArmPaths.afterProvider(path, EventHubArmSurface.NAMESPACE, ""));

        if (tail.size() == 1 && tail.getFirst().equalsIgnoreCase("checkNameAvailability")) {
            return "POST".equals(method) ? checkNameAvailability(req) : methodNotAllowed();
        }
        if (tail.isEmpty() || !tail.getFirst().equalsIgnoreCase(EventHubArmSurface.NAMESPACES)) {
            return unknownPath(tail);
        }

        String action = null;
        String resourcePath = path;
        String last = tail.getLast();
        // Only an authorization rule has these actions: .../authorizationRules/{rule}/{action}. Under any other
        // resource the segment stays in the path, which then names a type that is not served.
        // Types and names alternate from the first segment, so the types are at the even positions.
        if (tail.size() >= 5 && tail.size() % 2 == 1
                && tail.get(tail.size() - 3).equalsIgnoreCase("authorizationRules")
                && (last.equalsIgnoreCase("listKeys") || last.equalsIgnoreCase("regenerateKeys"))) {
            action = last.toLowerCase(Locale.ROOT);
            resourcePath = path.substring(0, path.length() - last.length() - 1);
        }
        Optional<ArmResourceId> parsed = ArmResourceId.parse(resourcePath);
        if (parsed.isEmpty() || parsed.get().subscriptionId() == null) {
            return unknownPath(tail);
        }
        ArmResourceId id = parsed.get();
        String kind = String.join("/", id.types()).toLowerCase(Locale.ROOT);
        boolean collection = id.isCollection();

        if (kind.equals("namespaces") && collection) {
            return "GET".equals(method) ? listNamespaces(req) : methodNotAllowed();
        }
        if (id.resourceGroup() == null) {
            return ArmErrors.notFound("The Resource '" + id.typePath() + "' was not found.");
        }
        if (kind.equals("namespaces")) {
            return switch (method) {
                case "PUT" -> putNamespace(req, id);
                case "GET" -> namespaces.get(id).map(stored -> ok(namespaceBody(req, stored.value())))
                        .orElseGet(() -> notFound(id));
                case "PATCH" -> patchNamespace(req, id);
                case "DELETE" -> deleteNamespace(id);
                default -> methodNotAllowed();
            };
        }

        ArmResourceId namespaceId = namespaceId(id);
        Optional<Namespace> namespace = namespaces.get(namespaceId).map(ArmResourceStore.Stored::value);
        if (namespace.isEmpty()) {
            return parentNotFound(id, namespaceId);
        }
        if (!CHILD_KINDS.contains(kind)) {
            return ArmErrors.notFound("The Microsoft.EventHub resource type '" + id.typePath()
                    + "' is not served by floci-az yet.");
        }
        // After a restart with persistent storage the namespace is stored but its broker is not running; start it
        // here, as the namespace PUT does.
        if (!holdsStoredHubs(namespace.get())) {
            Optional<Response> started = startBroker(namespace.get());
            if (started.isPresent()) {
                return started.get();
            }
        }
        Scope scope = new Scope(req, namespace.get(), id, collection, method);
        return switch (kind) {
            case "namespaces/authorizationrules" -> authorizationRules(scope, namespaceRules, NAMESPACE_RULE_TYPE, null,
                    action);
            case "namespaces/networkrulesets" -> networkRuleSets(scope);
            case "namespaces/eventhubs" -> eventHubs(scope);
            default -> {
                EventHub hub = eventHubs.get(hubId(scope)).map(ArmResourceStore.Stored::value).orElse(null);
                if (hub == null) {
                    yield parentNotFound(id, hubId(scope));
                }
                yield kind.equals("namespaces/eventhubs/consumergroups") ? consumerGroups(scope, hub)
                        : authorizationRules(scope, eventHubRules, EVENT_HUB_RULE_TYPE, hub.name(), action);
            }
        };
    }

    /** What a child request addresses: the stored namespace, the request id, whether it lists, and the method. */
    private record Scope(AzureRequest req, Namespace namespace, ArmResourceId id, boolean collection, String method) {

        /** The id of the resource the request names, under the stored namespace's casing. */
        String childId(String... segments) {
            return namespace.id() + "/" + String.join("/", segments);
        }
    }

    // ── Namespaces ───────────────────────────────────────────────────────────

    /** {@code Namespaces_CreateOrUpdate}: the body replaces the namespace; the keys and creation time stay. */
    private Response putNamespace(AzureRequest req, ArmResourceId id) {
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        Optional<Response> badIdentity = malformedIdentity(body);
        if (badIdentity.isPresent()) {
            return badIdentity.get();
        }
        Map<String, Object> sku = sku(body.get("sku"), null);
        Map<String, Object> properties = namespaceProperties(ArmJson.cast(body.get("properties")), Map.of());
        String location = location(req, body);

        ArmResourceStore.Written<Namespace> written;
        try {
            written = namespaces.createOrUpdate(id, existing -> {
                existing.ifPresent(stored -> refuseLocationChange(stored, location));
                String now = now();
                return new Namespace(existing.map(Namespace::id).orElse(id.id()),
                        existing.map(Namespace::name).orElse(id.name()), location,
                        new LinkedHashMap<>(ArmJson.cast(body.get("tags"))), sku,
                        identities.resolve(body.get("identity"), existing.map(Namespace::identity).orElse(null),
                                req.scope()),
                        properties, existing.map(Namespace::createdAt).orElse(now), now);
            });
        } catch (Refused refusal) {
            return refusal.response();
        }
        Namespace namespace = written.stored().value();
        // The broker starts only once the store has accepted the PUT, under the stored name: a refused PUT, or a PUT
        // spelling an existing namespace in another casing, must not start a broker nothing would ever stop.
        Optional<Response> started = startBroker(namespace);
        if (started.isPresent()) {
            if (written.created()) {
                namespaces.delete(ArmResourceId.parse(namespace.id()).orElseThrow());
            }
            return started.get();
        }
        ArmResourceId rootRule = ArmResourceId.parse(namespace.id() + "/authorizationRules/" + ROOT_RULE)
                .orElseThrow();
        namespaceRules.createOrUpdate(rootRule, existing -> existing.orElseGet(
                () -> new AuthorizationRule(rootRule.id(), ROOT_RULE, ALL_RIGHTS, newKey(), newKey())));
        LOG.infov("ARM: {0} Event Hubs namespace {1}", written.created() ? "created" : "updated", namespace.id());
        return Response.status(written.created() ? 201 : 200).entity(namespaceBody(req, namespace))
                .type("application/json").build();
    }

    /** {@code Namespaces_Update}: what the body carries replaces the namespace's; properties merge key by key. */
    private Response patchNamespace(AzureRequest req, ArmResourceId id) {
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        Optional<Response> badIdentity = malformedIdentity(body);
        if (badIdentity.isPresent()) {
            return badIdentity.get();
        }
        return namespaces.update(id, namespace -> new Namespace(namespace.id(), namespace.name(),
                        namespace.location(),
                        body.containsKey("tags") ? new LinkedHashMap<>(ArmJson.cast(body.get("tags")))
                                : namespace.tags(),
                        body.containsKey("sku") ? sku(body.get("sku"), namespace.sku()) : namespace.sku(),
                        body.containsKey("identity")
                                ? identities.resolve(body.get("identity"), namespace.identity(), req.scope())
                                : namespace.identity(),
                        namespaceProperties(ArmJson.cast(body.get("properties")), namespace.properties()),
                        namespace.createdAt(), now()))
                .map(stored -> ok(namespaceBody(req, stored.value())))
                .orElseGet(() -> notFound(id));
    }

    /**
     * {@code Namespaces_Delete}: removes the namespace with everything under it, and stops its broker. {@code 200} for a namespace that existed, {@code 204} for one that did not.
     */
    private Response deleteNamespace(ArmResourceId id) {
        synchronized (lock(id)) {
            Optional<ArmResourceStore.Stored<Namespace>> found = namespaces.get(id);
            if (found.isEmpty()) {
                return Response.noContent().build();
            }
            Namespace namespace = found.get().value();
            brokers.stopNamespace(namespace.name());
            supplied.remove(id.canonicalKey());
            deleteUnder(ArmResourceId.parse(namespace.id()).orElseThrow(),
                    List.of(namespaceRules, networkRuleSets, eventHubs, consumerGroups, eventHubRules));
            namespaces.delete(id);
            LOG.infov("ARM: deleted Event Hubs namespace {0}", namespace.id());
            return Response.ok().build();
        }
    }

    private static void deleteUnder(ArmResourceId parent, List<ArmResourceStore<?>> stores) {
        for (ArmResourceStore<?> children : stores) {
            children.under(parent).forEach(child -> children.delete(child.id()));
        }
    }

    private Object lock(ArmResourceId namespaceId) {
        return locks.computeIfAbsent(namespaceId.canonicalKey(), key -> new Object());
    }

    /** The namespaces of the request's subscription, or of its resource group when it names one. */
    private Response listNamespaces(AzureRequest req) {
        List<Map<String, Object>> value = scope(req)
                .map(scope -> namespaces.list(scope).stream().map(stored -> namespaceBody(req, stored.value()))
                        .toList())
                .orElse(List.of());
        return ok(Map.of("value", value));
    }

    /**
     * {@code Namespaces_CheckNameAvailability}: {@code InvalidName} for a name outside the namespace rule,
     * {@code NameInUse} for one an Event Hubs or Service Bus namespace in any subscription holds, as they share
     * {@code servicebus.windows.net}.
     */
    private Response checkNameAvailability(AzureRequest req) {
        String name = ArmJson.string(ArmJson.parseBodyStrict(req), "name", "");
        Map<String, Object> answer = new LinkedHashMap<>();
        if (!EventHubArmSurface.NAMESPACE_NAME.accepts(name)) {
            answer.put("nameAvailable", false);
            answer.put("reason", "InvalidName");
            answer.put("message", EventHubArmSurface.NAMESPACE_NAME.message(name));
        } else if (names.owner(cloud(req), CloudSuffix.SERVICEBUS, name).isPresent()) {
            answer.put("nameAvailable", false);
            answer.put("reason", "NameInUse");
            answer.put("message", "The specified service namespace is not available.");
        } else {
            answer.put("nameAvailable", true);
            answer.put("reason", "None");
            answer.put("message", "");
        }
        return ok(answer);
    }

    /**
     * The SKU as Azure answers it: what the body sends laid over {@code stored} (a PATCH may send only the capacity, or
     * only the name), else {@code Standard} with one unit.
     */
    private static Map<String, Object> sku(Object sent, Map<String, Object> stored) {
        Map<String, Object> body = ArmJson.cast(sent);
        Map<String, Object> base = stored == null ? Map.of() : stored;
        String requested = ArmJson.string(body, "name", ArmJson.string(base, "name", "Standard"));
        String name = SKUS.stream().filter(known -> known.equalsIgnoreCase(requested)).findFirst()
                .orElseThrow(() -> new Invalid("The SKU '" + requested + "' is invalid: it must be one of "
                        + String.join(", ", SKUS) + "."));
        Map<String, Object> sku = new LinkedHashMap<>();
        sku.put("name", name);
        sku.put("tier", name);
        sku.put("capacity", body.get("capacity") instanceof Number units ? units.intValue()
                : base.get("capacity") instanceof Number kept ? kept.intValue() : 1);
        return sku;
    }

    /**
     * The writable properties: {@code base} with what was sent laid over it, and Azure's defaults under both.
     * {@code maximumThroughputUnits} is always answered, {@code 0} when auto-inflate never set it, because azurerm
     * dereferences it on every read.
     */
    private static Map<String, Object> namespaceProperties(Map<String, Object> sent, Map<String, Object> base) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("minimumTlsVersion", "1.2");
        properties.put("publicNetworkAccess", "Enabled");
        properties.put("disableLocalAuth", false);
        properties.put("zoneRedundant", false);
        properties.put("isAutoInflateEnabled", false);
        properties.put("maximumThroughputUnits", 0);
        properties.putAll(base);
        sent.forEach((key, value) -> {
            if (!NAMESPACE_READ_ONLY.contains(key) && value != null) {
                properties.put(key, value);
            }
        });
        return properties;
    }

    /** Why the body's {@code identity} is refused, if it is: a misspelt type would otherwise drop the principal. */
    private static Optional<Response> malformedIdentity(Map<String, Object> body) {
        return ArmIdentities.malformed(body.get("identity"), "an Event Hubs namespace")
                .map(EventHubArmService::invalid);
    }

    /**
     * Starts the namespace's broker unless it runs: a mocked one when Event Hubs is mocked. It starts with the
     * configured event hubs and the stored ones; a broker that runs already, which
     * {@code PUT /{account}-eventhub/namespaces/{ns}} can have started without the stored ones, is given them. The
     * first broker binds the configured AMQP host ports; later ones get dynamic ports so they do not collide. Empty
     * when the broker runs; the ARM error otherwise.
     */
    private Optional<Response> startBroker(Namespace namespace) {
        ArmResourceId id = ArmResourceId.parse(namespace.id()).orElseThrow();
        synchronized (lock(id)) {
            // Read again under the lock: a delete that came between must not have its broker started again.
            return namespaces.get(id).isEmpty() ? Optional.of(notFound(id)) : startBroker(id, namespace.name());
        }
    }

    /** Whether the namespace's broker runs and was given the stored event hubs; every later write reaches it too. */
    private boolean holdsStoredHubs(Namespace namespace) {
        NamespaceState running = brokers.getNamespace(namespace.name()).orElse(null);
        return running != null
                && running == supplied.get(ArmResourceId.parse(namespace.id()).orElseThrow().canonicalKey());
    }

    private Optional<Response> startBroker(ArmResourceId namespaceId, String name) {
        EmulatorConfig.EventHubConfig eh = config.services().eventHub();
        Map<String, EntitySpec> stored = new LinkedHashMap<>();
        hubs(namespaceId).forEach(hub -> stored.put(hub.name(), brokerSpec(hub, groupNames(hub))));

        NamespaceState running = brokers.getNamespace(name).orElse(null);
        if (running == null && eh.mocked()) {
            running = brokers.registerMockedNamespace(name);
        } else if (running == null) {
            boolean first = brokers.listNamespaces().isEmpty();
            try {
                running = brokers.startNamespace(name,
                        ArtemisConfigGenerator.parseEntities(eh.entities(), eh.consumerGroups()), stored,
                        first ? eh.amqpPort() : 0, first ? eh.amqpTlsPort() : 0);
            } catch (RuntimeException e) {
                LOG.errorf(e, "Failed to start the broker of Event Hubs namespace '%s'", name);
                return Optional.of(ArmErrors.error(500, "InternalServerError",
                        "The broker of Event Hubs namespace '" + name + "' could not be started: " + e.getMessage()));
            }
        }
        // Nothing changes on a broker that started with them. One that ran already, or that another request started
        // in the meantime, may not have them.
        for (Map.Entry<String, EntitySpec> hub : stored.entrySet()) {
            Optional<Response> failed = applyToBroker(name, hub.getKey(), hub.getValue());
            if (failed.isPresent()) {
                return failed;
            }
        }
        supplied.put(namespaceId.canonicalKey(), running);
        return Optional.empty();
    }

    private Map<String, Object> namespaceBody(AzureRequest req, Namespace namespace) {
        CloudProfile cloud = cloud(req);
        ArmResourceId id = ArmResourceId.parse(namespace.id()).orElseThrow();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sku", namespace.sku());
        if (namespace.identity() != null) {
            body.put("identity", namespace.identity());
        }
        body.put("id", namespace.id());
        body.put("name", namespace.name());
        body.put("type", NAMESPACE_TYPE);
        body.put("location", namespace.location());
        body.put("tags", namespace.tags() == null ? Map.of() : namespace.tags());
        Map<String, Object> properties = new LinkedHashMap<>(namespace.properties());
        properties.put("provisioningState", "Succeeded");
        properties.put("status", "Active");
        properties.put("metricId", id.subscriptionId() + ":" + namespace.name().toLowerCase(Locale.ROOT));
        properties.put("createdAt", namespace.createdAt());
        properties.put("updatedAt", namespace.updatedAt());
        properties.put("serviceBusEndpoint", "https://" + namespace.name() + "."
                + suffix(cloud, CloudSuffix.SERVICEBUS) + ":443/");
        body.put("properties", properties);
        body.put("systemData", Map.of("createdAt", namespace.createdAt(), "lastModifiedAt", namespace.updatedAt()));
        return body;
    }

    // ── Network rule set ─────────────────────────────────────────────────────

    /**
     * {@code networkRuleSets/default}: answered for every namespace, with Azure's defaults until a PUT stores one,
     * because azurerm reads it after every namespace read and fails when it cannot.
     */
    private Response networkRuleSets(Scope scope) {
        if (scope.collection()) {
            return "GET".equals(scope.method())
                    ? ok(Map.of("value", List.of(networkRuleSetBody(scope)))) : methodNotAllowed();
        }
        if (!NETWORK_RULE_SET.equalsIgnoreCase(scope.id().name())) {
            return ArmErrors.notFound("The network rule set '" + scope.id().name() + "' was not found: a namespace"
                    + " has only 'default'.");
        }
        return switch (scope.method()) {
            case "GET" -> ok(networkRuleSetBody(scope));
            case "PUT" -> {
                Map<String, Object> sent = ArmJson.cast(ArmJson.parseBodyStrict(scope.req()).get("properties"));
                String id = scope.childId("networkRuleSets", NETWORK_RULE_SET);
                networkRuleSets.put(new NetworkRuleSet(id, new LinkedHashMap<>(sent)));
                yield ok(networkRuleSetBody(scope));
            }
            default -> methodNotAllowed();
        };
    }

    private Map<String, Object> networkRuleSetBody(Scope scope) {
        String id = scope.childId("networkRuleSets", NETWORK_RULE_SET);
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("publicNetworkAccess", scope.namespace().properties().getOrDefault("publicNetworkAccess",
                "Enabled"));
        properties.put("defaultAction", "Allow");
        properties.put("virtualNetworkRules", List.of());
        properties.put("ipRules", List.of());
        properties.put("trustedServiceAccessEnabled", false);
        networkRuleSets.get(ArmResourceId.parse(id).orElseThrow())
                .ifPresent(stored -> stored.value().properties().forEach((key, value) -> {
                    if (value != null) {
                        properties.put(key, value);
                    }
                }));
        return resource(id, NETWORK_RULE_SET, NETWORK_RULE_SET_TYPE, properties);
    }

    // ── Event hubs ───────────────────────────────────────────────────────────

    private Response eventHubs(Scope scope) {
        ArmResourceId namespaceId = ArmResourceId.parse(scope.namespace().id()).orElseThrow();
        if (scope.collection()) {
            return "GET".equals(scope.method())
                    ? ok(Map.of("value", hubs(namespaceId).stream().map(hub -> hubBody(scope, hub)).toList()))
                    : methodNotAllowed();
        }
        ArmResourceId id = hubId(scope);
        return switch (scope.method()) {
            case "GET" -> eventHubs.get(id).map(stored -> ok(hubBody(scope, stored.value())))
                    .orElseGet(() -> ArmErrors.notFound("The event hub '" + id.name() + "' could not be found."));
            case "PUT" -> putEventHub(scope, id);
            case "DELETE" -> deleteEventHub(scope, id);
            default -> methodNotAllowed();
        };
    }

    /** {@code EventHubs_CreateOrUpdate}: {@code 200} for a create too, as Azure answers. */
    private Response putEventHub(Scope scope, ArmResourceId id) {
        Map<String, Object> sent = ArmJson.cast(ArmJson.parseBodyStrict(scope.req()).get("properties"));
        synchronized (lock(namespaceId(id))) {
            Namespace namespace = currentNamespace(id);
            EventHub existing = eventHubs.get(id).map(ArmResourceStore.Stored::value).orElse(null);
            EventHub hub = eventHub(id, sent, existing, String.valueOf(namespace.sku().get("tier")));
            List<String> groups = existing == null ? List.of(DEFAULT_CONSUMER_GROUP) : groupNames(existing);
            Optional<Response> failed = applyToBroker(namespace.name(), hub.name(), brokerSpec(hub, groups));
            if (failed.isPresent()) {
                return failed.get();
            }
            eventHubs.put(hub);
            if (existing == null) {
                consumerGroups.put(new ConsumerGroup(hub.id() + "/consumergroups/" + DEFAULT_CONSUMER_GROUP,
                        DEFAULT_CONSUMER_GROUP, null, hub.createdAt(), hub.updatedAt()));
            }
            LOG.infov("ARM: {0} event hub {1}", existing == null ? "created" : "updated", hub.id());
            return ok(hubBody(scope, hub));
        }
    }

    /** {@code EventHubs_Delete}: removes the hub with its events, consumer groups and authorization rules. */
    private Response deleteEventHub(Scope scope, ArmResourceId id) {
        synchronized (lock(namespaceId(id))) {
            Optional<EventHub> hub = eventHubs.get(id).map(ArmResourceStore.Stored::value);
            if (hub.isEmpty()) {
                return Response.noContent().build();
            }
            Optional<Response> failed = applyToBroker(scope.namespace().name(), hub.get().name(), null);
            if (failed.isPresent()) {
                return failed.get();
            }
            deleteUnder(id, List.of(consumerGroups, eventHubRules));
            eventHubs.delete(id);
            LOG.infov("ARM: deleted event hub {0}", hub.get().id());
            return Response.ok().build();
        }
    }

    /**
     * The hub a PUT leaves. The partition count and the retention it does not send stay as they are; the status, the
     * user metadata and the capture settings are replaced.
     */
    private static EventHub eventHub(ArmResourceId id, Map<String, Object> sent, EventHub existing, String tier) {
        Quota quota = QUOTAS.get(tier);
        Long count = wholeNumber(sent, "partitionCount");
        int partitions = existing == null ? DEFAULT_PARTITIONS : existing.partitionCount();
        if (count != null && (existing == null || count != partitions)) {
            if (count < 1 || count > quota.partitions()) {
                throw new Invalid("The partition count " + count + " is invalid: an event hub in a " + tier
                        + " namespace has 1 to " + quota.partitions() + " partitions.");
            }
            if (existing != null && !tier.equals("Premium")) {
                throw new Invalid("The partition count of an event hub in a " + tier
                        + " namespace cannot be changed after it is created.");
            }
            if (existing != null && count < partitions) {
                throw new Invalid("The partition count of an event hub cannot be decreased: it is " + partitions + ".");
            }
            partitions = count.intValue();
        }
        String now = now();
        String metadata = ArmJson.string(sent, "userMetadata", null);
        Map<String, Object> capture = sent.get("captureDescription") == null ? null
                : new LinkedHashMap<>(ArmJson.cast(sent.get("captureDescription")));
        Retention retention = retention(sent, existing, tier, quota);
        return new EventHub(existing == null ? id.id() : existing.id(), existing == null ? id.name() : existing.name(),
                partitions, retention.policy(), retention.hours(), retention.tombstoneHours(),
                status(ArmJson.string(sent, "status", "Active")), metadata, capture,
                existing == null ? now : existing.createdAt(), now);
    }

    private record Retention(String policy, Long hours, Long tombstoneHours) {
    }

    /**
     * What the PUT makes of the retention. {@code retentionDescription} decides when it is sent. The older
     * {@code messageRetentionInDays} counts only when it differs from what the hub answers, because azurerm sends it
     * back on every update, rounded up from the hours; on a compacted hub it says nothing.
     */
    private static Retention retention(Map<String, Object> sent, EventHub existing, String tier, Quota quota) {
        Map<String, Object> description = ArmJson.cast(sent.get("retentionDescription"));
        String storedPolicy = existing == null ? DELETE_POLICY : existing.cleanupPolicy();
        String requested = ArmJson.string(description, "cleanupPolicy", storedPolicy);
        String policy = List.of(DELETE_POLICY, COMPACT_POLICY).stream().filter(requested::equalsIgnoreCase).findFirst()
                .orElseThrow(() -> new Invalid("The cleanup policy '" + requested + "' is invalid: it must be "
                        + DELETE_POLICY + " or " + COMPACT_POLICY + "."));
        if (policy.equals(COMPACT_POLICY)) {
            if (tier.equals("Basic")) {
                throw new Invalid("The cleanup policy Compact is not available in a Basic namespace.");
            }
            Long tombstone = wholeNumber(description, "tombstoneRetentionTimeInHours");
            return new Retention(policy, null, tombstone != null || existing == null ? tombstone
                    : existing.tombstoneRetentionHours());
        }
        Long stored = existing == null ? null : existing.retentionHours();
        Long days = wholeNumber(sent, "messageRetentionInDays");
        Long hours = wholeNumber(description, "retentionTimeInHours");
        if (hours == null && days != null && (stored == null || days != days(stored))) {
            if (days < 1 || days > quota.retentionHours() / HOURS_PER_DAY) {
                throw retentionOutOfRange(days + " days", tier, quota);
            }
            hours = days * HOURS_PER_DAY;
        }
        if (hours == null) {
            hours = stored != null ? stored : Math.min(DEFAULT_RETENTION_HOURS, quota.retentionHours());
        } else if (!hours.equals(stored) && (hours < 1 || hours > quota.retentionHours())) {
            throw retentionOutOfRange(hours + " hours", tier, quota);
        }
        return new Retention(policy, hours, null);
    }

    private static Invalid retentionOutOfRange(String sent, String tier, Quota quota) {
        return new Invalid("The message retention of " + sent + " is invalid: an event hub in a " + tier
                + " namespace keeps events for 1 to " + quota.retentionHours() + " hours.");
    }

    /** The hours as the whole days Azure answers in {@code messageRetentionInDays}: rounded up. */
    private static long days(long hours) {
        return Math.ceilDiv(hours, HOURS_PER_DAY);
    }

    private static String status(String sent) {
        return STATUSES.stream().filter(sent::equalsIgnoreCase).findFirst()
                .orElseThrow(() -> new Invalid("The status '" + sent + "' is invalid: it must be one of "
                        + String.join(", ", STATUSES) + "."));
    }

    /** A whole number property, or null when it is absent. */
    private static Long wholeNumber(Map<String, Object> properties, String name) {
        Object value = properties.get(name);
        if (value == null) {
            return null;
        }
        if (value instanceof Integer || value instanceof Long) {
            return ((Number) value).longValue();
        }
        throw new Invalid("The property '" + name + "' must be a whole number.");
    }

    private static Map<String, Object> hubBody(Scope scope, EventHub hub) {
        boolean compacted = COMPACT_POLICY.equals(hub.cleanupPolicy());
        Map<String, Object> retention = new LinkedHashMap<>();
        retention.put("cleanupPolicy", hub.cleanupPolicy());
        if (!compacted) {
            retention.put("retentionTimeInHours", hub.retentionHours());
        } else if (hub.tombstoneRetentionHours() != null) {
            retention.put("tombstoneRetentionTimeInHours", hub.tombstoneRetentionHours());
        }
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("retentionDescription", retention);
        properties.put("messageRetentionInDays", compacted ? Long.MAX_VALUE : days(hub.retentionHours()));
        properties.put("partitionCount", hub.partitionCount());
        properties.put("status", hub.status());
        if (hub.userMetadata() != null) {
            properties.put("userMetadata", hub.userMetadata());
        }
        if (hub.captureDescription() != null) {
            properties.put("captureDescription", hub.captureDescription());
        }
        properties.put("createdAt", hub.createdAt());
        properties.put("updatedAt", hub.updatedAt());
        properties.put("partitionIds", IntStream.range(0, hub.partitionCount()).mapToObj(String::valueOf).toList());
        return located(scope, resource(hub.id(), hub.name(), EVENT_HUB_TYPE, properties));
    }

    /** {@code body} with the namespace's location, which Azure answers on a hub and its consumer groups. */
    private static Map<String, Object> located(Scope scope, Map<String, Object> body) {
        body.put("location", scope.namespace().location());
        return body;
    }

    // ── Consumer groups ──────────────────────────────────────────────────────

    private Response consumerGroups(Scope scope, EventHub hub) {
        if (scope.collection()) {
            return "GET".equals(scope.method())
                    ? ok(Map.of("value", groups(hub).stream().map(group -> groupBody(scope, group)).toList()))
                    : methodNotAllowed();
        }
        ArmResourceId id = ArmResourceId.parse(hub.id() + "/consumergroups/" + scope.id().name()).orElseThrow();
        return switch (scope.method()) {
            case "GET" -> consumerGroups.get(id).map(stored -> ok(groupBody(scope, stored.value())))
                    .orElseGet(() -> ArmErrors.notFound("The consumer group '" + id.name() + "' could not be found."));
            case "PUT" -> putConsumerGroup(scope, id);
            case "DELETE" -> deleteConsumerGroup(id);
            default -> methodNotAllowed();
        };
    }

    /** {@code ConsumerGroups_CreateOrUpdate}: {@code 200} for a create too, as Azure answers. */
    private Response putConsumerGroup(Scope scope, ArmResourceId id) {
        Map<String, Object> sent = ArmJson.cast(ArmJson.parseBodyStrict(scope.req()).get("properties"));
        synchronized (lock(namespaceId(id))) {
            Namespace namespace = currentNamespace(id);
            EventHub hub = currentHub(id);
            Optional<ConsumerGroup> existing = consumerGroups.get(id).map(ArmResourceStore.Stored::value);
            if (existing.isEmpty()) {
                List<String> groups = new ArrayList<>(groupNames(hub));
                String tier = String.valueOf(namespace.sku().get("tier"));
                int most = QUOTAS.get(tier).consumerGroups();
                if (groups.size() >= most) {
                    throw new Invalid("The consumer group '" + id.name() + "' cannot be created: an event hub in a "
                            + tier + " namespace has at most " + most + ", " + DEFAULT_CONSUMER_GROUP + " included.");
                }
                groups.add(id.name());
                Optional<Response> failed = applyToBroker(namespace.name(), hub.name(), brokerSpec(hub, groups));
                if (failed.isPresent()) {
                    return failed.get();
                }
            }
            String now = now();
            ConsumerGroup group = new ConsumerGroup(existing.map(ConsumerGroup::id).orElse(id.id()),
                    existing.map(ConsumerGroup::name).orElse(id.name()), ArmJson.string(sent, "userMetadata", null),
                    existing.map(ConsumerGroup::createdAt).orElse(now), now);
            consumerGroups.put(group);
            return ok(groupBody(scope, group));
        }
    }

    private Response deleteConsumerGroup(ArmResourceId id) {
        if (DEFAULT_CONSUMER_GROUP.equalsIgnoreCase(id.name())) {
            throw new Invalid("The consumer group '" + DEFAULT_CONSUMER_GROUP + "' cannot be deleted.");
        }
        synchronized (lock(namespaceId(id))) {
            Optional<ConsumerGroup> group = consumerGroups.get(id).map(ArmResourceStore.Stored::value);
            if (group.isEmpty()) {
                return Response.noContent().build();
            }
            EventHub hub = currentHub(id);
            List<String> kept = groupNames(hub).stream().filter(name -> !name.equals(group.get().name())).toList();
            Optional<Response> failed = applyToBroker(currentNamespace(id).name(), hub.name(), brokerSpec(hub, kept));
            if (failed.isPresent()) {
                return failed.get();
            }
            consumerGroups.delete(id);
            return Response.ok().build();
        }
    }

    private static Map<String, Object> groupBody(Scope scope, ConsumerGroup group) {
        Map<String, Object> properties = new LinkedHashMap<>();
        if (group.userMetadata() != null) {
            properties.put("userMetadata", group.userMetadata());
        }
        properties.put("createdAt", group.createdAt());
        properties.put("updatedAt", group.updatedAt());
        return located(scope, resource(group.id(), group.name(), CONSUMER_GROUP_TYPE, properties));
    }

    // ── Event hubs on the broker ─────────────────────────────────────────────

    /** The stored hubs of a namespace, oldest first. */
    private List<EventHub> hubs(ArmResourceId namespaceId) {
        return eventHubs.under(namespaceId).stream().map(ArmResourceStore.Stored::value)
                .sorted(Comparator.comparing(EventHub::createdAt).thenComparing(EventHub::name)).toList();
    }

    /** The consumer groups of a hub: {@code $Default}, then oldest first. */
    private List<ConsumerGroup> groups(EventHub hub) {
        return consumerGroups.under(ArmResourceId.parse(hub.id()).orElseThrow()).stream()
                .map(ArmResourceStore.Stored::value)
                .sorted(Comparator.comparing((ConsumerGroup group) -> !DEFAULT_CONSUMER_GROUP.equals(group.name()))
                        .thenComparing(ConsumerGroup::createdAt).thenComparing(ConsumerGroup::name))
                .toList();
    }

    private List<String> groupNames(EventHub hub) {
        return groups(hub).stream().map(ConsumerGroup::name).toList();
    }

    private static EntitySpec brokerSpec(EventHub hub, List<String> groups) {
        return new EntitySpec(hub.partitionCount(), groups,
                hub.retentionHours() == null ? COMPACTED_RETENTION : Duration.ofHours(hub.retentionHours()));
    }

    /** Gives the broker the hub, or removes it for a null {@code spec}; the ARM error if the broker did not take it. */
    private Optional<Response> applyToBroker(String namespace, String hub, EntitySpec spec) {
        try {
            brokers.applyHub(namespace, hub, spec);
            return Optional.empty();
        } catch (RuntimeException e) {
            LOG.errorf(e, "Failed to change event hub '%s' on the broker of namespace '%s'", hub, namespace);
            return Optional.of(ArmErrors.error(500, "InternalServerError", "The broker of Event Hubs namespace '"
                    + namespace + "' could not change event hub '" + hub + "': " + e.getMessage()));
        }
    }

    /** The namespace of {@code id} as it is stored now, read under its lock. */
    private Namespace currentNamespace(ArmResourceId id) {
        ArmResourceId namespaceId = namespaceId(id);
        return namespaces.get(namespaceId).map(ArmResourceStore.Stored::value)
                .orElseThrow(() -> new Refused(parentNotFound(id, namespaceId)));
    }

    /** The hub of the consumer group or rule {@code id} as it is stored now, read under the namespace's lock. */
    private EventHub currentHub(ArmResourceId id) {
        ArmResourceId hubId = ArmResourceId.parse(namespaceId(id).id() + "/eventhubs/" + id.names().get(1))
                .orElseThrow();
        return eventHubs.get(hubId).map(ArmResourceStore.Stored::value)
                .orElseThrow(() -> new Refused(parentNotFound(id, hubId)));
    }

    /** The id of the event hub a request names, under the stored namespace's casing. */
    private static ArmResourceId hubId(Scope scope) {
        return ArmResourceId.parse(scope.childId("eventhubs", scope.id().names().get(1))).orElseThrow();
    }

    // ── Authorization rules ──────────────────────────────────────────────────

    /**
     * The shared access authorization rules of the namespace ({@code entityPath} null) or of the event hub
     * {@code entityPath}, kept in {@code store} and answered with {@code type}: create, read, list, delete, and the
     * {@code listKeys} and {@code regenerateKeys} actions. {@code RootManageSharedAccessKey} is created with the
     * namespace; an event hub is created with none.
     */
    private Response authorizationRules(Scope scope, ArmResourceStore<AuthorizationRule> store, String type,
                                        String entityPath, String action) {
        String parentId = entityPath == null ? scope.namespace().id() : scope.childId("eventhubs", entityPath);
        if (scope.collection()) {
            if (!"GET".equals(scope.method())) {
                return methodNotAllowed();
            }
            ArmResourceId parent = ArmResourceId.parse(parentId).orElseThrow();
            return ok(Map.of("value", store.under(parent).stream()
                    .filter(stored -> stored.id().names().size() == parent.names().size() + 1)
                    .map(stored -> ruleBody(stored.value(), type)).toList()));
        }
        ArmResourceId id = ArmResourceId.parse(parentId + "/authorizationRules/" + scope.id().name()).orElseThrow();
        if (action != null) {
            if (!"POST".equals(scope.method())) {
                return methodNotAllowed();
            }
            Optional<AuthorizationRule> rule = store.get(id).map(ArmResourceStore.Stored::value);
            if (rule.isEmpty()) {
                return ruleNotFound(id);
            }
            if (!action.equals("regeneratekeys")) {
                return ok(accessKeys(scope, rule.get(), entityPath));
            }
            Map<String, Object> body = ArmJson.parseBodyStrict(scope.req());
            synchronized (lock(namespaceId(id))) {
                return regenerate(store, id, body).map(keys -> ok(accessKeys(scope, keys, entityPath)))
                        .orElseGet(() -> ruleNotFound(id));
            }
        }
        return switch (scope.method()) {
            case "GET" -> store.get(id).map(stored -> ok(ruleBody(stored.value(), type)))
                    .orElseGet(() -> ruleNotFound(id));
            case "PUT" -> {
                List<String> rights = rights(ArmJson.cast(ArmJson.parseBodyStrict(scope.req()).get("properties")));
                // Under the lock a delete of the parent holds, and with the parent read again: a rule stored after that
                // delete would come back, keys included, with the next parent of the name.
                synchronized (lock(namespaceId(id))) {
                    if (entityPath == null) {
                        currentNamespace(id);
                    } else {
                        currentHub(id);
                    }
                    AuthorizationRule rule = store.createOrUpdate(id, existing -> existing
                            .map(stored -> new AuthorizationRule(stored.id(), stored.name(), rights,
                                    stored.primaryKey(), stored.secondaryKey()))
                            .orElseGet(() -> new AuthorizationRule(id.id(), id.name(), rights, newKey(), newKey())))
                            .stored().value();
                    yield ok(ruleBody(rule, type));
                }
            }
            case "DELETE" -> store.delete(id).isPresent() ? Response.ok().build() : Response.noContent().build();
            default -> methodNotAllowed();
        };
    }

    /** The rule with a new key, or empty when it was deleted in the meantime. */
    private Optional<AuthorizationRule> regenerate(ArmResourceStore<AuthorizationRule> store, ArmResourceId id,
                                         Map<String, Object> body) {
        String keyType = ArmJson.string(body, "keyType", "");
        if (!keyType.equalsIgnoreCase("PrimaryKey") && !keyType.equalsIgnoreCase("SecondaryKey")) {
            throw new Invalid("The 'keyType' must be PrimaryKey or SecondaryKey.");
        }
        String sent = ArmJson.string(body, "key", null);
        String key = sent == null || sent.isBlank() ? newKey() : sent;
        boolean primary = keyType.equalsIgnoreCase("PrimaryKey");
        return store.update(id, rule -> primary ? rule.withKeys(key, rule.secondaryKey())
                        : rule.withKeys(rule.primaryKey(), key))
                .map(ArmResourceStore.Stored::value);
    }

    private static List<String> rights(Map<String, Object> properties) {
        if (!(properties.get("rights") instanceof List<?> sent) || sent.isEmpty()) {
            throw new Invalid("The 'rights' of an authorization rule are required: one or more of "
                    + String.join(", ", ALL_RIGHTS) + ".");
        }
        List<String> rights = new ArrayList<>();
        for (Object right : sent) {
            String known = ALL_RIGHTS.stream().filter(name -> name.equalsIgnoreCase(String.valueOf(right)))
                    .findFirst()
                    .orElseThrow(() -> new Invalid("The right '" + right + "' is invalid: it must be one of "
                            + String.join(", ", ALL_RIGHTS) + "."));
            if (!rights.contains(known)) {
                rights.add(known);
            }
        }
        if (rights.contains("Manage") && !(rights.contains("Listen") && rights.contains("Send"))) {
            throw new Invalid("An authorization rule with the Manage right must also have Listen and Send.");
        }
        return rights;
    }

    private static Map<String, Object> ruleBody(AuthorizationRule rule, String type) {
        return resource(rule.id(), rule.name(), type, Map.of("rights", rule.rights()));
    }

    /** {@code AccessKeys}: the keys and the connection strings built on them, without the alias ones. */
    private Map<String, Object> accessKeys(Scope scope, AuthorizationRule rule, String entityPath) {
        String endpoint = endpoint(scope.req(), scope.namespace().name());
        Map<String, Object> keys = new LinkedHashMap<>();
        keys.put("primaryConnectionString", connectionString(endpoint, rule.name(), rule.primaryKey(), entityPath));
        keys.put("secondaryConnectionString", connectionString(endpoint, rule.name(), rule.secondaryKey(),
                entityPath));
        keys.put("primaryKey", rule.primaryKey());
        keys.put("secondaryKey", rule.secondaryKey());
        keys.put("keyName", rule.name());
        return keys;
    }

    private static String connectionString(String endpoint, String keyName, String key, String entityPath) {
        return "Endpoint=" + endpoint + ";SharedAccessKeyName=" + keyName + ";SharedAccessKey=" + key
                + ";UseDevelopmentEmulator=true" + (entityPath == null ? "" : ";EntityPath=" + entityPath);
    }

    /**
     * The AMQP endpoint a client on the host reaches the namespace's broker on, as
     * {@code GET /{account}-eventhub/namespaces/{ns}/connection} reports it: the client host and the published plain
     * AMQP port. A mocked broker has none, so the request's host and the configured AMQP port stand in.
     */
    private String endpoint(AzureRequest req, String broker) {
        Optional<NamespaceState> state = brokers.getNamespace(broker);
        if (state.isPresent() && !state.get().mocked() && state.get().amqpHostPort() > 0) {
            String host = state.get().clientHost() == null ? "localhost" : state.get().clientHost();
            return "sb://" + host + ":" + state.get().amqpHostPort();
        }
        String host = URI.create(RequestUrls.resolveBaseUrl(req, config)).getHost();
        return "sb://" + (host == null ? "localhost" : host) + ":" + config.services().eventHub().amqpPort();
    }

    private String newKey() {
        byte[] key = new byte[KEY_BYTES];
        random.nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    // ── Resource index, global names, reset ──────────────────────────────────

    @Override
    public boolean indexEnabled() {
        return config.services().eventHub().enabled();
    }

    /** The index entries of the namespaces in {@code scope}; their children are deleted with them. */
    @Override
    public List<Map<String, Object>> indexEntries(ArmScope scope) {
        return namespaces.list(scope).stream().map(ArmResourceStore.Stored::value)
                .map(namespace -> ArmResources.indexEntry(namespace.id(), namespace.name(), NAMESPACE_TYPE,
                        namespace.location(), stringTags(namespace.tags())))
                .toList();
    }

    /** Every stored namespace owns {@code {name}.servicebus.windows.net}, which Service Bus namespaces share. */
    @Override
    public List<Claim> globalNames() {
        return namespaces.all().stream()
                .map(stored -> new Claim(CloudSuffix.SERVICEBUS, stored.id().name(), stored.id()))
                .toList();
    }

    @Override
    public boolean holds(CloudSuffix suffix, String name, ArmResourceId owner) {
        return suffix == CloudSuffix.SERVICEBUS
                && namespaces.get(owner).filter(stored -> name.equalsIgnoreCase(stored.id().name())).isPresent();
    }

    /** Forgets every ARM resource: {@code POST /_floci/state/reset}. The brokers stop with the handler's own reset. */
    @Override
    public void clear() {
        for (ArmResourceStore<?> store : List.of(namespaces, namespaceRules, networkRuleSets, eventHubs,
                consumerGroups, eventHubRules)) {
            store.clear();
        }
        supplied.clear();
    }

    // ── Request reading ──────────────────────────────────────────────────────

    /** The id of the namespace a request under {@code namespaces/{ns}} addresses. */
    private static ArmResourceId namespaceId(ArmResourceId id) {
        String name = id.names().isEmpty() ? "" : id.names().getFirst();
        return ArmResourceId.parse("/subscriptions/" + id.subscriptionId() + "/resourceGroups/" + id.resourceGroup()
                + "/providers/" + EventHubArmSurface.NAMESPACE + "/namespaces/" + name).orElseThrow();
    }

    /** The canonical location of the PUT: the one the gate's location rule read, else the body's, else the default. */
    private String location(AzureRequest req, Map<String, Object> body) {
        if (req.armCall() != null && req.armCall().normalizedLocation() != null) {
            return req.armCall().normalizedLocation();
        }
        String sent = ArmJson.string(body, "location", null);
        return sent == null ? defaults.defaultLocation(req.scope()) : CloudCatalog.normalizeLocation(cloud(req), sent);
    }

    private static Map<String, String> stringTags(Map<String, Object> tags) {
        Map<String, String> strings = new LinkedHashMap<>();
        if (tags != null) {
            tags.forEach((key, value) -> strings.put(key, String.valueOf(value)));
        }
        return strings;
    }

    private static String suffix(CloudProfile cloud, CloudSuffix suffix) {
        return cloud.suffix(suffix)
                .or(() -> CloudCatalog.forNameOrPublic(CloudCatalog.PUBLIC_CLOUD).suffix(suffix))
                .orElseThrow();
    }

    private static Optional<ArmScope> scope(AzureRequest req) {
        if (req.scope() == null || req.scope().subscriptionId() == null) {
            return Optional.empty();
        }
        return Optional.of(new ArmScope(req.scope().subscriptionId(), req.scope().resourceGroup()));
    }

    private static CloudProfile cloud(AzureRequest req) {
        return req.scope() == null ? CloudCatalog.forNameOrPublic(CloudCatalog.PUBLIC_CLOUD) : req.scope().cloud();
    }

    private static String now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS).toString();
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

    private static Map<String, Object> resource(String id, String name, String type, Map<String, Object> properties) {
        Map<String, Object> resource = new LinkedHashMap<>();
        resource.put("id", id);
        resource.put("name", name);
        resource.put("type", type);
        resource.put("properties", properties);
        return resource;
    }

    // ── Refusals ─────────────────────────────────────────────────────────────

    /** A request body the contract refuses; answered as {@code 400 BadRequest}. */
    private static final class Invalid extends RuntimeException {
        Invalid(String message) {
            super(message, null, false, false);
        }
    }

    /** A write refused by a check that reads what is stored, thrown from inside a store change or a lock. */
    private static final class Refused extends RuntimeException {
        private final transient Response response;

        Refused(Response response) {
            super(null, null, false, false);
            this.response = response;
        }

        Response response() {
            return response;
        }
    }

    /** Refuses a PUT that moves an existing namespace: ARM fixes a resource's location at creation. */
    private static void refuseLocationChange(Namespace namespace, String location) {
        if (!namespace.location().equalsIgnoreCase(location)) {
            throw new Refused(ArmErrors.error(400, "InvalidResourceLocation", "The resource '" + namespace.name()
                    + "' already exists in location '" + namespace.location() + "' in resource group '"
                    + ArmResourceId.parse(namespace.id()).map(ArmResourceId::resourceGroup).orElse("")
                    + "'. A resource with the same name cannot be created in location '" + location
                    + "'. Please select a new resource name."));
        }
    }

    // ── Responses ────────────────────────────────────────────────────────────

    private static Response ok(Object body) {
        return Response.ok(body).type("application/json").build();
    }

    private static Response notFound(ArmResourceId id) {
        return ArmErrors.notFound("The Resource '" + EventHubArmSurface.NAMESPACE + "/namespaces/" + id.name()
                + "' under resource group '" + id.resourceGroup()
                + "' was not found. For more details please go to https://aka.ms/ARMResourceNotFoundFix");
    }

    private static Response parentNotFound(ArmResourceId id, ArmResourceId parentId) {
        return ArmErrors.error(404, "ParentResourceNotFound", "Failed to perform the operation on resource(s) of"
                + " type '" + id.typePath() + "', because the parent resource '" + parentId.id()
                + "' could not be found.");
    }

    private static Response ruleNotFound(ArmResourceId id) {
        return ArmErrors.notFound("The authorization rule '" + id.name() + "' could not be found.");
    }

    private static Response unknownPath(List<String> tail) {
        return ArmErrors.notFound("Unknown Microsoft.EventHub path: " + String.join("/", tail));
    }

    private static Response invalid(String message) {
        return ArmErrors.error(400, "BadRequest", message);
    }

    private static Response methodNotAllowed() {
        return Response.status(405).build();
    }
}
