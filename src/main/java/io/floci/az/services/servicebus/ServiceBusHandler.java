package io.floci.az.services.servicebus;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.AzureServiceHandler;
import io.floci.az.core.ServiceRoutes;
import io.floci.az.core.StoredObject;
import io.floci.az.core.arm.ArmPaths;
import io.floci.core.json.CoreJackson;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import io.floci.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * HTTP management handler for the Service Bus service.
 * Entity and rule mutations share this bean's monitor because topic updates also change
 * subscription settings. Each stored change and its broker update must finish together.
 *
 * <p>Supports two routing modes:
 *
 * <p><b>Spec-compatible paths</b> (used by {@code ServiceBusAdministrationClient}):
 * <pre>
 *   GET    /{account}-servicebus/$namespaceinfo                        — namespace info
 *   GET    /{account}-servicebus/$Resources/queues                     — list queues
 *   GET    /{account}-servicebus/$Resources/topics                     — list topics
 *   GET    /{account}-servicebus/{entityName}                          — get queue or topic
 *   PUT    /{account}-servicebus/{entityName}                          — create queue or topic
 *   DELETE /{account}-servicebus/{entityName}                          — delete queue or topic
 *   GET    /{account}-servicebus/{topicName}/subscriptions             — list subscriptions
 *   GET    /{account}-servicebus/{topicName}/subscriptions/{sub}       — get subscription
 *   PUT    /{account}-servicebus/{topicName}/subscriptions/{sub}       — create subscription
 *   DELETE /{account}-servicebus/{topicName}/subscriptions/{sub}       — delete subscription
 *   GET    /{account}-servicebus/{topicName}/subscriptions/{sub}/rules         — list rules
 *   GET    /{account}-servicebus/{topicName}/subscriptions/{sub}/rules/{rule}  — get rule
 *   PUT    /{account}-servicebus/{topicName}/subscriptions/{sub}/rules/{rule}  — create/update rule
 *   DELETE /{account}-servicebus/{topicName}/subscriptions/{sub}/rules/{rule}  — delete rule
 * </pre>
 *
 * <p><b>Custom paths</b> (with explicit namespace, for programmatic setup):
 * <pre>
 *   GET    /{account}-servicebus/namespaces               — list namespaces
 *   PUT    /{account}-servicebus/namespaces/{ns}          — start namespace on-demand
 *   DELETE /{account}-servicebus/namespaces/{ns}          — stop namespace
 *   GET    /{account}-servicebus/{ns}/queues              — list queues in namespace
 *   PUT    /{account}-servicebus/{ns}/queues/{name}       — create queue in namespace
 *   ...etc for topics and subscriptions
 * </pre>
 */
@ApplicationScoped
public class ServiceBusHandler implements AzureServiceHandler, Resettable {

    private static final Logger LOG = Logger.getLogger(ServiceBusHandler.class);
    private static final int BROKER_ROLLBACK_ATTEMPTS = 3;

    private static final String ATOM_XML_CONTENT_TYPE = "application/atom+xml;charset=utf-8";
    private static final String XML_PROLOG = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>";
    private static final String DEFAULT_NAMESPACE = ServiceBusNamespaceManager.DEFAULT_NAMESPACE;
    /** Main Service Bus namespace for entity descriptions. */
    private static final String SB_NS = "http://schemas.microsoft.com/netservices/2010/10/servicebus/connect";
    /** Separate namespace used by CountDetails child elements (per spec). */
    private static final String SB_COUNT_NS = "http://schemas.microsoft.com/netservices/2011/06/servicebus";
    private static final DateTimeFormatter ISO8601 = ServiceBusModels.ISO8601;

    private static final ObjectMapper MAPPER = CoreJackson.isoDateMapper();

    private final EmulatorConfig config;
    private final ServiceBusNamespaceManager namespaceManager;
    private final StorageBackend<String, StoredObject> store;
    /** The {@code Microsoft.ServiceBus} management plane; null for a handler built without one, as in unit tests. */
    private final ServiceBusArmService arm;

    @Inject
    public ServiceBusHandler(EmulatorConfig config,
                              ServiceBusNamespaceManager namespaceManager,
                              StorageFactory storageFactory,
                              ServiceBusArmService arm) {
        this.config = config;
        this.namespaceManager = namespaceManager;
        this.store = storageFactory.create("servicebus");
        this.arm = arm;
    }

    /** A handler without the management plane, for tests of the Atom API. */
    ServiceBusHandler(EmulatorConfig config,
                      ServiceBusNamespaceManager namespaceManager,
                      StorageFactory storageFactory) {
        this(config, namespaceManager, storageFactory, null);
    }

    @Override
    public String getServiceType() {
        return "servicebus";
    }

    @Override
    public boolean enabled(String serviceType) {
        return config.services().serviceBus().enabled();
    }


    @Override

    public ServiceRoutes routes() {
        return ServiceRoutes.builder()
                .host(".servicebus.windows.net")
                .account("-servicebus", "servicebus")
                .provider(ServiceBusArmSurface.NAMESPACE)
                .build();

    }

    @Override
    public Response handle(AzureRequest req) {
        String path = req.resourcePath();
        String account = req.accountName();

        if (arm != null && ArmPaths.hasProvider(path, ServiceBusArmSurface.NAMESPACE)) {
            return arm.handle(req);
        }

        // ── Spec paths (start with $) ─────────────────────────────────────────
        if ("$namespaceinfo".equals(path)) {
            return handleNamespaceInfo(account);
        }
        if (path.startsWith("$Resources/")) {
            String entityType = path.substring("$Resources/".length()).split("\\?")[0];
            return handleListResources(account, entityType);
        }

        // ── Custom namespace management ───────────────────────────────────────
        if ("namespaces".equals(path)) {
            return handleListNamespaces(req);
        }
        if (path.startsWith("namespaces/")) {
            String rest = path.substring("namespaces/".length());
            int slash = rest.indexOf('/');
            String ns = slash < 0 ? rest : rest.substring(0, slash);
            return handleNamespace(req, ns);
        }

        // ── Dispatch by path structure ────────────────────────────────────────
        int firstSlash = path.indexOf('/');

        if (firstSlash < 0) {
            // Single segment: spec entity CRUD (queue or topic)
            return handleSpecEntityCrud(req, account, path);
        }

        String first = path.substring(0, firstSlash);
        String rest  = path.substring(firstSlash + 1);

        // Detect old custom paths by second segment being "queues" or "topics"
        int secondSlash = rest.indexOf('/');
        String second = secondSlash < 0 ? rest : rest.substring(0, secondSlash);

        if ("queues".equals(second)) {
            // Old custom: {namespace}/queues[/{name}]
            String entityPath = secondSlash < 0 ? "queues" : "queues/" + rest.substring(secondSlash + 1);
            return routeEntityRequest(req, account, first, entityPath);
        }
        if ("topics".equals(second)) {
            // Old custom: {namespace}/topics[/{name}[/subscriptions[/{sub}]]]
            String entityPath = secondSlash < 0 ? "topics" : "topics/" + rest.substring(secondSlash + 1);
            return routeEntityRequest(req, account, first, entityPath);
        }
        if ("subscriptions".equalsIgnoreCase(second)) {
            // Spec: {topicName}/subscriptions[/{subName}]
            String subRest = secondSlash < 0 ? "" : rest.substring(secondSlash + 1);
            return handleSpecSubscriptionPath(req, account, first, subRest);
        }

        return notFound("Path not found: " + path);
    }

    // ── Spec: namespace info ──────────────────────────────────────────────────

    private Response handleNamespaceInfo(String account) {
        Optional<String> activeNs = resolveActiveNamespace();
        String now = ISO8601.format(Instant.now());
        String nsName = activeNs.orElse(account);
        String xml = "<entry xmlns=\"http://www.w3.org/2005/Atom\">"
                + "<id>https://localhost/$namespaceinfo</id>"
                + "<title type=\"text\">" + nsName + "</title>"
                + "<updated>" + now + "</updated>"
                + "<content type=\"application/xml\">"
                + "<NamespaceInfo xmlns=\"" + SB_NS + "\">"
                + "<Name>" + nsName + "</Name>"
                + "<MessagingSKU>Standard</MessagingSKU>"
                + "<NamespaceType>Messaging</NamespaceType>"
                + "<CreatedTime>" + now + "</CreatedTime>"
                + "<ModifiedTime>" + now + "</ModifiedTime>"
                + "</NamespaceInfo>"
                + "</content>"
                + "</entry>";
        return atomEntry(200, xml);
    }

    // ── Spec: list resources (queues or topics) ───────────────────────────────

    private Response handleListResources(String account, String entityType) {
        String ns = resolveActiveNamespace().orElse(null);
        if (ns == null) {
            return emptyFeed(entityType);
        }
        if ("queues".equals(entityType)) {
            return handleListQueues(account, ns);
        }
        if ("topics".equals(entityType)) {
            return handleListTopics(account, ns);
        }
        return notFound("Unknown entity type: " + entityType);
    }

    private Response emptyFeed(String entityType) {
        String now = ISO8601.format(Instant.now());
        return Response.ok(XML_PROLOG
                + "<feed xmlns=\"http://www.w3.org/2005/Atom\">"
                + "<title type=\"text\">" + entityType + "</title>"
                + "<updated>" + now + "</updated>"
                + "</feed>")
                .type(ATOM_XML_CONTENT_TYPE).build();
    }

    // ── Spec: entity CRUD (queue or topic by body) ────────────────────────────

    private Response handleSpecEntityCrud(AzureRequest req, String account, String entityName) {
        String ns = resolveActiveNamespace().orElse(null);
        if (ns == null) {
            return Response.status(503)
                    .entity("{\"error\":\"No Service Bus namespace is running\"}")
                    .type("application/json").build();
        }

        return switch (req.method()) {
            case "GET"          -> handleSpecEntityGet(account, ns, storedQueueOrTopicName(account, ns, entityName));
            case "PUT", "POST"  -> handleSpecEntityPut(req, account, ns, entityName);
            case "DELETE"       -> handleSpecEntityDelete(account, ns, storedQueueOrTopicName(account, ns, entityName));
            default             -> Response.status(405).build();
        };
    }

    private Response handleSpecEntityGet(String account, String ns, String entityName) {
        // Check queues first, then topics
        String qKey = queueKey(account, ns, entityName);
        Optional<StoredObject> qObj = store.get(qKey);
        if (qObj.isPresent()) {
            ServiceBusModels.QueueEntity q = fromBytes(qObj.get().data(), ServiceBusModels.QueueEntity.class);
            return atomEntry(200, queueEntryXml(ns, q));
        }
        String tKey = topicKey(account, ns, entityName);
        Optional<StoredObject> tObj = store.get(tKey);
        if (tObj.isPresent()) {
            ServiceBusModels.TopicEntity t = fromBytes(tObj.get().data(), ServiceBusModels.TopicEntity.class);
            return atomEntry(200, topicEntryXml(ns, t));
        }
        return notFoundAtom(entityName + " not found");
    }

    private Response handleSpecEntityPut(AzureRequest req, String account, String ns, String requestedName) {
        String body = readBody(req);
        boolean isQueue = body.isEmpty() || body.contains("QueueDescription");
        boolean isTopic = !isQueue && body.contains("TopicDescription");
        String entityName = isTopic
                ? storedName(topicPrefix(account, ns), requestedName)
                : storedName(queuePrefix(account, ns), requestedName);
        boolean requiresSession = body.contains("<RequiresSession>true</RequiresSession>");
        ServiceBusEntityXml.DuplicateDetectionSettings duplicateDetection;
        ServiceBusEntityXml.MessageLifetimeSettings lifetime;
        ServiceBusEntityXml.DeliverySettings delivery;
        ServiceBusEntityXml.EntityMetadata metadata;
        try {
            duplicateDetection = ServiceBusEntityXml.duplicateDetection(body);
            lifetime = ServiceBusEntityXml.parseMessageLifetime(body);
            delivery = ServiceBusEntityXml.parseDelivery(body);
            metadata = ServiceBusEntityXml.parseMetadata(body);
        } catch (IllegalArgumentException e) {
            return badRequestAtom(e.getMessage());
        }

        if (isTopic) {
            return isUpdate(req)
                    ? handleUpdateTopic(account, ns, entityName, duplicateDetection, lifetime, metadata,
                            ServiceBusEntityXml.parseFixedSettings(body))
                    : createUnlessExists(topicPrefix(account, ns), entityName, entityName,
                            () -> handleCreateTopic(account, ns, entityName, duplicateDetection, lifetime, metadata));
        }
        // Default to queue (empty body, QueueDescription, or ambiguous)
        if (isUpdate(req)) {
            return handleUpdateQueue(account, ns, entityName, requiresSession, duplicateDetection,
                    lifetime, delivery, metadata, ServiceBusEntityXml.parseFixedSettings(body));
        }
        return createUnlessExists(queuePrefix(account, ns), entityName, entityName, () -> handleCreateQueue(
                account, ns, entityName, requiresSession, duplicateDetection, lifetime, delivery, metadata));
    }

    private Response handleSpecEntityDelete(String account, String ns, String entityName) {
        String qKey = queueKey(account, ns, entityName);
        if (store.get(qKey).isPresent()) {
            return handleDeleteQueue(account, ns, entityName);
        }
        String tKey = topicKey(account, ns, entityName);
        if (store.get(tKey).isPresent()) {
            return handleDeleteTopic(account, ns, entityName);
        }
        return notFoundAtom(entityName + " not found");
    }

    // ── Spec: subscription paths ──────────────────────────────────────────────

    private Response handleSpecSubscriptionPath(AzureRequest req, String account,
                                                  String topicName, String subRest) {
        String ns = resolveActiveNamespace().orElse(null);
        if (ns == null) {
            return notFoundAtom("No running namespace for subscriptions");
        }
        String storedTopic = storedName(topicPrefix(account, ns), topicName);
        if (subRest.isEmpty()) {
            return handleListSubscriptions(account, ns, storedTopic);
        }
        Response response = handleSubscriptionSubPath(req, account, ns, storedTopic, subRest);
        return response != null ? response
                : notFoundAtom("Path not found: " + topicName + "/subscriptions/" + subRest);
    }

    /**
     * Routes {@code {subName}[/rules[/{ruleName}]]} for both the spec and legacy paths.
     * Returns {@code null} when the tail is not a recognised subscription sub-path,
     * letting each caller keep its own not-found response format.
     */
    private Response handleSubscriptionSubPath(AzureRequest req, String account, String namespace,
                                                String topicName, String subRest) {
        int slash = subRest.indexOf('/');
        if (slash < 0) {
            return handleSubscriptionCrud(req, account, namespace, topicName,
                    storedName(subPrefix(account, namespace, topicName), subRest));
        }
        String subName = storedName(subPrefix(account, namespace, topicName), subRest.substring(0, slash));
        String tail = subRest.substring(slash + 1);
        if ("rules".equalsIgnoreCase(tail)) {
            return "GET".equals(req.method())
                    ? handleListRules(account, namespace, topicName, subName)
                    : Response.status(405).build();
        }
        if (tail.regionMatches(true, 0, "rules/", 0, "rules/".length())) {
            return handleRuleCrud(req, account, namespace, topicName, subName,
                    storedName(rulePrefix(account, namespace, topicName, subName), tail.substring("rules/".length())));
        }
        return null;
    }

    // ── Namespace management ──────────────────────────────────────────────────

    private Response handleListNamespaces(AzureRequest req) {
        StringBuilder sb = new StringBuilder("{\"namespaces\":[");
        boolean first = true;
        for (Map.Entry<String, ServiceBusNamespaceManager.NamespaceState> e :
                namespaceManager.listNamespaces().entrySet()) {
            if (!first) sb.append(",");
            first = false;
            appendNamespaceJson(req, sb, e.getKey(), e.getValue());
        }
        sb.append("]}");
        return Response.ok(sb.toString()).type("application/json").build();
    }

    private Response handleNamespace(AzureRequest req, String namespaceName) {
        return switch (req.method()) {
            case "GET"          -> handleGetNamespace(req, namespaceName);
            case "PUT", "POST"  -> handleCreateNamespace(req, namespaceName);
            case "DELETE"       -> handleDeleteNamespace(namespaceName);
            default             -> Response.status(405).entity("{\"error\":\"Method not allowed\"}")
                                       .type("application/json").build();
        };
    }

    private Response handleGetNamespace(AzureRequest req, String namespaceName) {
        return namespaceManager.getNamespace(namespaceName)
                .map(state -> {
                    StringBuilder sb = new StringBuilder();
                    appendNamespaceJson(req, sb, namespaceName, state);
                    return Response.ok(sb.toString()).type("application/json").build();
                })
                .orElseGet(() -> notFound("Namespace not found: " + namespaceName));
    }

    private Response handleCreateNamespace(AzureRequest req, String namespaceName) {
        Optional<ServiceBusNamespaceManager.NamespaceState> existing =
                namespaceManager.getNamespace(namespaceName);
        if (existing.isPresent()) {
            StringBuilder sb = new StringBuilder();
            appendNamespaceJson(req, sb, namespaceName, existing.get());
            return Response.ok(sb.toString()).type("application/json").build();
        }

        if (config.services().serviceBus().mocked()) {
            ServiceBusNamespaceManager.NamespaceState state =
                    namespaceManager.startMockedNamespace(namespaceName);
            StringBuilder json = new StringBuilder();
            appendNamespaceJson(req, json, namespaceName, state);
            return Response.status(201).entity(json.toString()).type("application/json").build();
        }

        EmulatorConfig.ServiceBusConfig sb = config.services().serviceBus();
        int amqpPort = sb.amqpPort();
        int amqpTlsPort = sb.amqpTlsPort();

        try {
            Map<String, Object> body = parseJsonBody(req);
            if (body.containsKey("amqpPort")) {
                amqpPort = toInt(body.get("amqpPort"));
            }
            if (body.containsKey("amqpTlsPort")) {
                amqpTlsPort = toInt(body.get("amqpTlsPort"));
            }
        } catch (Exception ignored) {
        }

        try {
            ServiceBusNamespaceManager.NamespaceState state =
                    namespaceManager.startNamespace(namespaceName, amqpPort, amqpTlsPort);
            StringBuilder json = new StringBuilder();
            appendNamespaceJson(req, json, namespaceName, state);
            return Response.status(201).entity(json.toString()).type("application/json").build();
        } catch (Exception e) {
            LOG.errorf(e, "Failed to start Service Bus namespace '%s'", namespaceName);
            return Response.status(500)
                    .entity("{\"error\":\"Failed to start namespace: " + e.getMessage() + "\"}")
                    .type("application/json").build();
        }
    }

    private Response handleDeleteNamespace(String namespaceName) {
        boolean stopped = namespaceManager.stopNamespace(namespaceName);
        if (!stopped) {
            return notFound("Namespace not found: " + namespaceName);
        }
        return Response.noContent().build();
    }

    // ── Old custom entity routing ─────────────────────────────────────────────

    private Response routeEntityRequest(AzureRequest req, String account,
                                         String namespace, String entityPath) {
        if ("queues".equals(entityPath)) {
            return handleListQueues(account, namespace);
        }
        if (entityPath.startsWith("queues/")) {
            String queueName = storedName(queuePrefix(account, namespace), entityPath.substring("queues/".length()));
            return handleQueueCrud(req, account, namespace, queueName);
        }
        if ("topics".equals(entityPath)) {
            return handleListTopics(account, namespace);
        }
        if (entityPath.startsWith("topics/")) {
            String rest = entityPath.substring("topics/".length());
            int slash = rest.indexOf('/');
            if (slash < 0) {
                return handleTopicCrud(req, account, namespace, storedName(topicPrefix(account, namespace), rest));
            }
            String topicName = storedName(topicPrefix(account, namespace), rest.substring(0, slash));
            String sub = rest.substring(slash + 1);
            if ("subscriptions".equalsIgnoreCase(sub)) {
                return handleListSubscriptions(account, namespace, topicName);
            }
            if (sub.regionMatches(true, 0, "subscriptions/", 0, "subscriptions/".length())) {
                String subRest = sub.substring("subscriptions/".length());
                Response response = handleSubscriptionSubPath(req, account, namespace, topicName, subRest);
                if (response != null) {
                    return response;
                }
            }
        }
        return notFound("Path not found: " + entityPath);
    }

    // ── Queue CRUD ────────────────────────────────────────────────────────────

    private Response handleListQueues(String account, String namespace) {
        List<ServiceBusModels.QueueEntity> queues =
                scanDirectChildren(queuePrefix(account, namespace))
                .stream()
                .map(obj -> fromBytes(obj.data(), ServiceBusModels.QueueEntity.class))
                .filter(q -> q != null)
                .toList();
        return Response.ok(queueFeedXml(namespace, queues)).type(ATOM_XML_CONTENT_TYPE).build();
    }

    private Response handleQueueCrud(AzureRequest req, String account, String namespace, String queueName) {
        return switch (req.method()) {
            case "GET"          -> handleGetQueue(account, namespace, queueName);
            case "PUT", "POST"  -> {
                String body = readBody(req);
                boolean requiresSession = body.contains("<RequiresSession>true</RequiresSession>");
                try {
                    ServiceBusEntityXml.DuplicateDetectionSettings duplicateDetection =
                            ServiceBusEntityXml.duplicateDetection(body);
                    ServiceBusEntityXml.MessageLifetimeSettings lifetime =
                            ServiceBusEntityXml.parseMessageLifetime(body);
                    ServiceBusEntityXml.DeliverySettings delivery = ServiceBusEntityXml.parseDelivery(body);
                    ServiceBusEntityXml.EntityMetadata metadata = ServiceBusEntityXml.parseMetadata(body);
                    yield isUpdate(req)
                            ? handleUpdateQueue(account, namespace, queueName, requiresSession,
                                    duplicateDetection, lifetime, delivery, metadata,
                                    ServiceBusEntityXml.parseFixedSettings(body))
                            : createUnlessExists(queuePrefix(account, namespace), queueName, queueName,
                                    () -> handleCreateQueue(account, namespace, queueName, requiresSession,
                                            duplicateDetection, lifetime, delivery, metadata));
                } catch (IllegalArgumentException e) {
                    yield badRequestAtom(e.getMessage());
                }
            }
            case "DELETE"       -> handleDeleteQueue(account, namespace, queueName);
            default             -> Response.status(405).build();
        };
    }

    private Response handleGetQueue(String account, String namespace, String queueName) {
        String key = queueKey(account, namespace, queueName);
        return store.get(key)
                .map(obj -> {
                    ServiceBusModels.QueueEntity q = fromBytes(obj.data(), ServiceBusModels.QueueEntity.class);
                    return atomEntry(200, queueEntryXml(namespace, q));
                })
                .orElseGet(() -> notFoundAtom("Queue not found: " + queueName));
    }

    Response handleCreateQueue(String account, String namespace, String queueName,
                                boolean requiresSession,
                                ServiceBusEntityXml.DuplicateDetectionSettings duplicateDetection,
                                ServiceBusEntityXml.MessageLifetimeSettings lifetime,
                                ServiceBusEntityXml.DeliverySettings delivery) {
        return handleCreateQueue(account, namespace, queueName, requiresSession, duplicateDetection,
                lifetime, delivery, ServiceBusEntityXml.EntityMetadata.DEFAULTS);
    }

    synchronized Response handleCreateQueue(String account, String namespace, String queueName,
                                boolean requiresSession,
                                ServiceBusEntityXml.DuplicateDetectionSettings duplicateDetection,
                                ServiceBusEntityXml.MessageLifetimeSettings lifetime,
                                ServiceBusEntityXml.DeliverySettings delivery,
                                ServiceBusEntityXml.EntityMetadata metadata) {
        String key = queueKey(account, namespace, queueName);
        if (store.get(key).isPresent()) {
            ServiceBusModels.QueueEntity existing =
                    fromBytes(store.get(key).get().data(), ServiceBusModels.QueueEntity.class);
            return atomEntry(200, queueEntryXml(namespace, existing));
        }
        try {
            ServiceBusEntityXml.checkEntityName(queueName);
        } catch (IllegalArgumentException e) {
            return badRequestAtom(e.getMessage());
        }

        if (namespaceManager.getNamespace(namespace).isEmpty()) {
            lazyStartNamespace(namespace);
        }
        ServiceBusModels.QueueEntity queue = newQueue(
                queueName, requiresSession, duplicateDetection, lifetime, delivery, metadata);
        store.put(key, toStoredObject(key, queue));

        try {
            namespaceManager.jolokiaCreateQueue(namespace, queueName,
                    queue.requiresSession(), queue.lockDurationSeconds(),
                    queue.maxDeliveryCount(), duplicateDetection, lifetime);
        } catch (Exception e) {
            LOG.warnf(e, "Failed to provision queue '%s' in Artemis for namespace '%s'", queueName, namespace);
        }

        return atomEntry(201, queueEntryXml(namespace, queue));
    }

    /**
     * Applies a PUT with {@code If-Match} (the SDKs' update call) to an existing queue. As in Azure,
     * a missing queue answers 404 and a change to RequiresSession or RequiresDuplicateDetection 400.
     */
    synchronized Response handleUpdateQueue(String account, String namespace, String queueName,
                                       boolean requiresSession,
                                       ServiceBusEntityXml.DuplicateDetectionSettings duplicateDetection,
                                       ServiceBusEntityXml.MessageLifetimeSettings lifetime,
                                       ServiceBusEntityXml.DeliverySettings delivery,
                                       ServiceBusEntityXml.EntityMetadata metadata,
                                       ServiceBusEntityXml.FixedSettings fixed) {
        String key = queueKey(account, namespace, queueName);
        Optional<StoredObject> stored = store.get(key);
        if (stored.isEmpty()) {
            return notFoundAtom("Queue not found: " + queueName);
        }
        ServiceBusModels.QueueEntity existing =
                fromBytes(stored.get().data(), ServiceBusModels.QueueEntity.class);
        if (fixed.changesRequiresSession(existing.requiresSession())) {
            return fixedSettingChanged("RequiresSession", "Queue");
        }
        if (fixed.changesRequiresDuplicateDetection(existing.requiresDuplicateDetection())) {
            return fixedSettingChanged("RequiresDuplicateDetection", "Queue");
        }
        ServiceBusModels.QueueEntity queue = newQueue(
                queueName, requiresSession, duplicateDetection, lifetime, delivery, metadata)
                .updating(existing);
        store.put(key, toStoredObject(key, queue));

        try {
            namespaceManager.jolokiaUpdateQueue(namespace, queueName,
                    queue.requiresSession(), queue.lockDurationSeconds(), queue.maxDeliveryCount(),
                    new ServiceBusEntityXml.DuplicateDetectionSettings(
                            queue.requiresDuplicateDetection(), queue.duplicateDetectionHistorySeconds()),
                    lifetime);
        } catch (Exception e) {
            LOG.warnf(e, "Failed to update queue '%s' in Artemis for namespace '%s'", queueName, namespace);
        }

        return atomEntry(200, queueEntryXml(namespace, queue));
    }

    private ServiceBusModels.QueueEntity newQueue(
            String queueName, boolean requiresSession,
            ServiceBusEntityXml.DuplicateDetectionSettings duplicateDetection,
            ServiceBusEntityXml.MessageLifetimeSettings lifetime,
            ServiceBusEntityXml.DeliverySettings delivery,
            ServiceBusEntityXml.EntityMetadata metadata) {
        EmulatorConfig.ServiceBusConfig sb = config.services().serviceBus();
        return ServiceBusModels.QueueEntity.defaults(
                queueName,
                delivery.maxDeliveryCount() != null ? delivery.maxDeliveryCount() : sb.maxDeliveryCount(),
                delivery.lockDurationSeconds() != null ? delivery.lockDurationSeconds() : sb.lockDurationSeconds(),
                requiresSession, duplicateDetection, lifetime, metadata);
    }

    synchronized Response handleDeleteQueue(String account, String namespace, String queueName) {
        String key = queueKey(account, namespace, queueName);
        if (store.get(key).isEmpty()) {
            return notFoundAtom("Queue not found: " + queueName);
        }
        store.delete(key);
        try {
            namespaceManager.jolokiaDeleteQueue(namespace, queueName);
        } catch (Exception e) {
            LOG.warnf(e, "Failed to remove queue '%s' from Artemis for namespace '%s'", queueName, namespace);
        }
        return Response.ok().build();
    }

    // ── Topic CRUD ────────────────────────────────────────────────────────────

    private Response handleListTopics(String account, String namespace) {
        List<ServiceBusModels.TopicEntity> topics =
                scanDirectChildren(topicPrefix(account, namespace))
                .stream()
                .map(obj -> fromBytes(obj.data(), ServiceBusModels.TopicEntity.class))
                .filter(t -> t != null)
                .toList();
        return Response.ok(topicFeedXml(namespace, topics)).type(ATOM_XML_CONTENT_TYPE).build();
    }

    private Response handleTopicCrud(AzureRequest req, String account, String namespace, String topicName) {
        return switch (req.method()) {
            case "GET"          -> handleGetTopic(account, namespace, topicName);
            case "PUT", "POST"  -> {
                String body = readBody(req);
                try {
                    ServiceBusEntityXml.DuplicateDetectionSettings duplicateDetection =
                            ServiceBusEntityXml.duplicateDetection(body);
                    ServiceBusEntityXml.MessageLifetimeSettings lifetime =
                            ServiceBusEntityXml.parseMessageLifetime(body);
                    ServiceBusEntityXml.EntityMetadata metadata = ServiceBusEntityXml.parseMetadata(body);
                    yield isUpdate(req)
                            ? handleUpdateTopic(account, namespace, topicName, duplicateDetection,
                                    lifetime, metadata, ServiceBusEntityXml.parseFixedSettings(body))
                            : createUnlessExists(topicPrefix(account, namespace), topicName, topicName,
                                    () -> handleCreateTopic(account, namespace, topicName, duplicateDetection,
                                            lifetime, metadata));
                } catch (IllegalArgumentException e) {
                    yield badRequestAtom(e.getMessage());
                }
            }
            case "DELETE"       -> handleDeleteTopic(account, namespace, topicName);
            default             -> Response.status(405).build();
        };
    }

    private Response handleGetTopic(String account, String namespace, String topicName) {
        String key = topicKey(account, namespace, topicName);
        return store.get(key)
                .map(obj -> {
                    ServiceBusModels.TopicEntity t = fromBytes(obj.data(), ServiceBusModels.TopicEntity.class);
                    return atomEntry(200, topicEntryXml(namespace, t));
                })
                .orElseGet(() -> notFoundAtom("Topic not found: " + topicName));
    }

    Response handleCreateTopic(
            String account, String namespace, String topicName,
            ServiceBusEntityXml.DuplicateDetectionSettings duplicateDetection,
            ServiceBusEntityXml.MessageLifetimeSettings lifetime) {
        return handleCreateTopic(account, namespace, topicName, duplicateDetection, lifetime,
                ServiceBusEntityXml.EntityMetadata.DEFAULTS);
    }

    synchronized Response handleCreateTopic(
            String account, String namespace, String topicName,
            ServiceBusEntityXml.DuplicateDetectionSettings duplicateDetection,
            ServiceBusEntityXml.MessageLifetimeSettings lifetime,
            ServiceBusEntityXml.EntityMetadata metadata) {
        String key = topicKey(account, namespace, topicName);
        if (store.get(key).isPresent()) {
            ServiceBusModels.TopicEntity existing =
                    fromBytes(store.get(key).get().data(), ServiceBusModels.TopicEntity.class);
            return atomEntry(200, topicEntryXml(namespace, existing));
        }
        try {
            ServiceBusEntityXml.checkEntityName(topicName);
        } catch (IllegalArgumentException e) {
            return badRequestAtom(e.getMessage());
        }

        if (namespaceManager.getNamespace(namespace).isEmpty()) {
            lazyStartNamespace(namespace);
        }
        ServiceBusModels.TopicEntity topic =
                ServiceBusModels.TopicEntity.defaults(topicName, duplicateDetection, lifetime, metadata);
        store.put(key, toStoredObject(key, topic));

        try {
            namespaceManager.jolokiaCreateTopic(namespace, topicName, duplicateDetection);
        } catch (Exception e) {
            LOG.warnf(e, "Failed to provision topic '%s' in Artemis for namespace '%s'", topicName, namespace);
        }

        return atomEntry(201, topicEntryXml(namespace, topic));
    }

    /**
     * Applies an update to an existing topic. Subscription expiry depends on the topic's
     * DefaultMessageTimeToLive, so every subscription is re-applied to the broker as well.
     */
    synchronized Response handleUpdateTopic(
            String account, String namespace, String topicName,
            ServiceBusEntityXml.DuplicateDetectionSettings duplicateDetection,
            ServiceBusEntityXml.MessageLifetimeSettings lifetime,
            ServiceBusEntityXml.EntityMetadata metadata,
            ServiceBusEntityXml.FixedSettings fixed) {
        String key = topicKey(account, namespace, topicName);
        Optional<StoredObject> stored = store.get(key);
        if (stored.isEmpty()) {
            return notFoundAtom("Topic not found: " + topicName);
        }
        ServiceBusModels.TopicEntity existing =
                fromBytes(stored.get().data(), ServiceBusModels.TopicEntity.class);
        if (fixed.changesRequiresDuplicateDetection(existing.requiresDuplicateDetection())) {
            return fixedSettingChanged("RequiresDuplicateDetection", "Topic");
        }
        ServiceBusModels.TopicEntity topic = ServiceBusModels.TopicEntity
                .defaults(topicName, duplicateDetection, lifetime, metadata)
                .updating(existing);
        store.put(key, toStoredObject(key, topic));

        try {
            namespaceManager.jolokiaUpdateTopic(namespace, topicName, duplicateDetection(topic));
            for (StoredObject object : scanDirectChildren(subPrefix(account, namespace, topicName))) {
                ServiceBusModels.SubscriptionEntity sub =
                        fromBytes(object.data(), ServiceBusModels.SubscriptionEntity.class);
                updateSubscriptionInBroker(namespace, topic, sub);
            }
        } catch (Exception e) {
            LOG.warnf(e, "Failed to update topic '%s' in Artemis for namespace '%s'", topicName, namespace);
        }

        return atomEntry(200, topicEntryXml(namespace, topic));
    }

    synchronized Response handleDeleteTopic(String account, String namespace, String topicName) {
        String topicKey = topicKey(account, namespace, topicName);
        if (store.get(topicKey).isEmpty()) {
            return notFoundAtom("Topic not found: " + topicName);
        }

        String subPrefix = subPrefix(account, namespace, topicName);
        List<ServiceBusModels.SubscriptionEntity> subscriptions = scanDirectChildren(subPrefix)
                .stream()
                .map(obj -> fromBytes(obj.data(), ServiceBusModels.SubscriptionEntity.class))
                .filter(Objects::nonNull)
                .toList();
        store.scan(k -> k.startsWith(subPrefix)).forEach(obj -> store.delete(obj.key()));
        store.delete(topicKey);

        try {
            for (ServiceBusModels.SubscriptionEntity subscription : subscriptions) {
                namespaceManager.jolokiaDeleteSubscription(
                        namespace, topicName, subscription.name());
            }
            namespaceManager.jolokiaDeleteTopic(namespace, topicName);
        } catch (Exception e) {
            LOG.warnf(e, "Failed to remove topic '%s' from Artemis for namespace '%s'", topicName, namespace);
        }
        return Response.ok().build();
    }

    // ── Subscription CRUD ─────────────────────────────────────────────────────

    private Response handleListSubscriptions(String account, String namespace, String topicName) {
        List<ServiceBusModels.SubscriptionEntity> subs =
                scanDirectChildren(subPrefix(account, namespace, topicName))
                .stream()
                .map(obj -> fromBytes(obj.data(), ServiceBusModels.SubscriptionEntity.class))
                .filter(s -> s != null)
                .toList();
        return Response.ok(subscriptionFeedXml(namespace, topicName, subs))
                .type(ATOM_XML_CONTENT_TYPE).build();
    }

    private Response handleSubscriptionCrud(AzureRequest req, String account,
                                              String namespace, String topicName, String subName) {
        return switch (req.method()) {
            case "GET"          -> handleGetSubscription(account, namespace, topicName, subName);
            case "PUT", "POST"  -> {
                String body = readBody(req);
                boolean requiresSession = body.contains("<RequiresSession>true</RequiresSession>");
                try {
                    ServiceBusEntityXml.MessageLifetimeSettings lifetime =
                            ServiceBusEntityXml.parseMessageLifetime(body);
                    ServiceBusEntityXml.DeliverySettings delivery = ServiceBusEntityXml.parseDelivery(body);
                    if (isUpdate(req)) {
                        yield handleUpdateSubscription(account, namespace, topicName, subName,
                                lifetime, delivery, ServiceBusEntityXml.parseMetadata(body),
                                ServiceBusEntityXml.parseFixedSettings(body));
                    }
                    yield createUnlessExists(subPrefix(account, namespace, topicName), subName,
                            topicName + "/Subscriptions/" + subName,
                            () -> handleCreateSubscription(account, namespace, topicName, subName,
                                    requiresSession, body, lifetime, delivery));
                } catch (IllegalArgumentException e) {
                    yield badRequestAtom(e.getMessage());
                }
            }
            case "DELETE"       -> handleDeleteSubscription(account, namespace, topicName, subName);
            default             -> Response.status(405).build();
        };
    }

    private Response handleGetSubscription(String account, String namespace,
                                             String topicName, String subName) {
        String key = subKey(account, namespace, topicName, subName);
        return store.get(key)
                .map(obj -> {
                    ServiceBusModels.SubscriptionEntity s =
                            fromBytes(obj.data(), ServiceBusModels.SubscriptionEntity.class);
                    return atomEntry(200, subscriptionEntryXml(namespace, s));
                })
                .orElseGet(() -> notFoundAtom("Subscription not found: " + subName));
    }

    Response handleCreateSubscription(String account, String namespace,
                                       String topicName, String subName,
                                       boolean requiresSession, String body,
                                       ServiceBusEntityXml.MessageLifetimeSettings lifetime,
                                       ServiceBusEntityXml.DeliverySettings delivery) {
        return handleCreateSubscription(account, namespace, topicName, subName,
                requiresSession, lifetime, delivery, ServiceBusEntityXml.parseMetadata(body),
                () -> ServiceBusRuleXml.parseDefaultRule(topicName, subName, body)
                        .orElseGet(() -> ServiceBusModels.RuleEntity.trueFilter(
                                topicName, subName, "$Default")));
    }

    Response handleCreateSubscription(String account, String namespace,
                                       String topicName, String subName,
                                       boolean requiresSession,
                                       ServiceBusEntityXml.MessageLifetimeSettings lifetime,
                                       ServiceBusEntityXml.DeliverySettings delivery,
                                       ServiceBusModels.RuleEntity initialRule) {
        return handleCreateSubscription(account, namespace, topicName, subName,
                requiresSession, lifetime, delivery, ServiceBusEntityXml.EntityMetadata.DEFAULTS, initialRule);
    }

    Response handleCreateSubscription(String account, String namespace,
                                       String topicName, String subName,
                                       boolean requiresSession,
                                       ServiceBusEntityXml.MessageLifetimeSettings lifetime,
                                       ServiceBusEntityXml.DeliverySettings delivery,
                                       ServiceBusEntityXml.EntityMetadata metadata,
                                       ServiceBusModels.RuleEntity initialRule) {
        return handleCreateSubscription(account, namespace, topicName, subName,
                requiresSession, lifetime, delivery, metadata, () -> initialRule);
    }

    private synchronized Response handleCreateSubscription(String account, String namespace,
                                               String topicName, String subName,
                                               boolean requiresSession,
                                               ServiceBusEntityXml.MessageLifetimeSettings lifetime,
                                               ServiceBusEntityXml.DeliverySettings delivery,
                                               ServiceBusEntityXml.EntityMetadata metadata,
                                               Supplier<ServiceBusModels.RuleEntity> initialRuleSupplier) {
        Optional<StoredObject> storedTopic = store.get(topicKey(account, namespace, topicName));
        if (storedTopic.isEmpty()) {
            return notFoundAtom("Topic not found: " + topicName);
        }
        ServiceBusModels.TopicEntity topic = fromBytes(
                storedTopic.get().data(), ServiceBusModels.TopicEntity.class);

        String key = subKey(account, namespace, topicName, subName);
        if (store.get(key).isPresent()) {
            ServiceBusModels.SubscriptionEntity existing =
                    fromBytes(store.get(key).get().data(), ServiceBusModels.SubscriptionEntity.class);
            return atomEntry(200, subscriptionEntryXml(namespace, existing));
        }

        ServiceBusModels.RuleEntity initialRule = initialRuleSupplier.get();
        String selector;
        try {
            ServiceBusEntityXml.checkSubscriptionOrRuleName(subName);
            ServiceBusEntityXml.checkSubscriptionOrRuleName(initialRule.name());
            selector = ServiceBusRuleSelector.forRule(initialRule);
        } catch (IllegalArgumentException e) {
            return badRequestAtom(e.getMessage());
        }

        ServiceBusModels.SubscriptionEntity sub =
                newSubscription(topicName, subName, requiresSession, lifetime, delivery, metadata);
        store.put(key, toStoredObject(key, sub));
        String ruleStoreKey = ruleKey(account, namespace, topicName, subName, initialRule.name());
        store.put(ruleStoreKey, toStoredObject(ruleStoreKey, initialRule));
        warnOnActionIgnored(initialRule);

        try {
            provisionSubscription(namespace, topic, sub, selector);
        } catch (Exception e) {
            LOG.warnf(e, "Failed to provision subscription '%s/%s' in Artemis for namespace '%s'",
                    topicName, subName, namespace);
        }

        return atomEntry(201, subscriptionEntryXml(namespace, sub));
    }

    /**
     * Applies an update to an existing subscription; its rules are left as they are. A missing
     * subscription answers 404 and a change to RequiresSession 400, as in Azure.
     */
    synchronized Response handleUpdateSubscription(String account, String namespace,
                                              String topicName, String subName,
                                              ServiceBusEntityXml.MessageLifetimeSettings lifetime,
                                              ServiceBusEntityXml.DeliverySettings delivery,
                                              ServiceBusEntityXml.EntityMetadata metadata,
                                              ServiceBusEntityXml.FixedSettings fixed) {
        Optional<StoredObject> storedTopic = store.get(topicKey(account, namespace, topicName));
        if (storedTopic.isEmpty()) {
            return notFoundAtom("Topic not found: " + topicName);
        }
        ServiceBusModels.TopicEntity topic = fromBytes(
                storedTopic.get().data(), ServiceBusModels.TopicEntity.class);
        String key = subKey(account, namespace, topicName, subName);
        Optional<StoredObject> stored = store.get(key);
        if (stored.isEmpty()) {
            return notFoundAtom("Subscription not found: " + subName);
        }
        ServiceBusModels.SubscriptionEntity existing =
                fromBytes(stored.get().data(), ServiceBusModels.SubscriptionEntity.class);
        if (fixed.changesRequiresSession(existing.requiresSession())) {
            return fixedSettingChanged("RequiresSession", "Subscription");
        }
        ServiceBusModels.SubscriptionEntity sub = newSubscription(
                topicName, subName, existing.requiresSession(), lifetime, delivery, metadata)
                .updating(existing);
        store.put(key, toStoredObject(key, sub));

        try {
            updateSubscriptionInBroker(namespace, topic, sub);
        } catch (Exception e) {
            LOG.warnf(e, "Failed to update subscription '%s/%s' in Artemis for namespace '%s'",
                    topicName, subName, namespace);
        }

        return atomEntry(200, subscriptionEntryXml(namespace, sub));
    }

    private ServiceBusModels.SubscriptionEntity newSubscription(
            String topicName, String subName, boolean requiresSession,
            ServiceBusEntityXml.MessageLifetimeSettings lifetime,
            ServiceBusEntityXml.DeliverySettings delivery,
            ServiceBusEntityXml.EntityMetadata metadata) {
        EmulatorConfig.ServiceBusConfig sb = config.services().serviceBus();
        return ServiceBusModels.SubscriptionEntity.defaults(
                topicName, subName,
                delivery.maxDeliveryCount() != null ? delivery.maxDeliveryCount() : sb.maxDeliveryCount(),
                delivery.lockDurationSeconds() != null ? delivery.lockDurationSeconds() : sb.lockDurationSeconds(),
                requiresSession, lifetime, metadata);
    }

    private void provisionSubscription(String namespace, ServiceBusModels.TopicEntity topic,
                                        ServiceBusModels.SubscriptionEntity sub, String selector) {
        namespaceManager.jolokiaCreateSubscription(
                namespace, sub.topicName(), sub.name(), selector,
                sub.requiresSession(), sub.lockDurationSeconds(),
                sub.maxDeliveryCount(),
                duplicateDetection(topic),
                subscriptionLifetime(topic, sub));
    }

    private void updateSubscriptionInBroker(String namespace, ServiceBusModels.TopicEntity topic,
                                            ServiceBusModels.SubscriptionEntity sub) {
        namespaceManager.jolokiaUpdateSubscription(
                namespace, sub.topicName(), sub.name(),
                sub.requiresSession(), sub.lockDurationSeconds(),
                sub.maxDeliveryCount(),
                duplicateDetection(topic),
                subscriptionLifetime(topic, sub));
    }

    private static ServiceBusEntityXml.MessageLifetimeSettings subscriptionLifetime(
            ServiceBusModels.TopicEntity topic, ServiceBusModels.SubscriptionEntity sub) {
        return new ServiceBusEntityXml.MessageLifetimeSettings(
                Math.min(topic.defaultMessageTtlMillis(), sub.defaultMessageTtlMillis()),
                sub.deadLetteringOnMessageExpiration());
    }

    /** The SDKs' update calls are a PUT with {@code If-Match: *}; a create sends no If-Match. */
    private static boolean isUpdate(AzureRequest req) {
        return req.headers() != null && req.headers().getHeaderString("If-Match") != null;
    }

    /**
     * A create (a PUT without {@code If-Match}) of an entity that already exists answers 409, which every SDK maps to
     * MessagingEntityAlreadyExists from the status alone. Only the Atom requests and the AMQP add-rule go through
     * here: the topology loader and the ARM plane call the create methods directly and keep their 200 for an existing
     * entity. The check and the
     * create run under the handler's lock, the one the create methods take, so two concurrent creates cannot both pass.
     * The existence check matches names ignoring case under that lock too, so a create of {@code JOBS} racing one of
     * {@code jobs} cannot store both.
     */
    private synchronized Response createUnlessExists(String prefix, String name, String entityPath,
                                                     Supplier<Response> create) {
        if (store.get(prefix + storedName(prefix, name)).isPresent()) {
            return errorAtom(409, "The messaging entity '" + entityPath + "' already exists.");
        }
        return create.get();
    }

    private static ServiceBusEntityXml.DuplicateDetectionSettings duplicateDetection(
            ServiceBusModels.TopicEntity topic) {
        return new ServiceBusEntityXml.DuplicateDetectionSettings(
                topic.requiresDuplicateDetection(), topic.duplicateDetectionHistorySeconds());
    }

    /**
     * Every broker starts empty, while persistent storage keeps entity definitions across a
     * restart. Create calls return early for a stored entity, so restore them here or the broker
     * never gets them. Messages live in the broker and are not restored.
     */
    void onBrokerStarted(@Observes ServiceBusBrokerStarted started) {
        String namespace = started.namespace();
        List<StoredObject> stored = store.scan(key -> namespace.equals(namespaceOf(key)));
        restore(stored, path -> path.startsWith("queues/"),
                object -> restoreQueue(namespace, object));
        restore(stored, path -> path.startsWith("topics/") && !path.contains("/subscriptions/"),
                object -> restoreTopic(namespace, object));
        restore(stored, path -> path.contains("/subscriptions/") && !path.contains("/rules/"),
                object -> restoreSubscription(namespace, object));
    }

    private static String namespaceOf(String key) {
        String[] parts = key.split("/", 4);
        return parts.length == 4 ? parts[2] : null;
    }

    private static void restore(List<StoredObject> stored, Predicate<String> entityPath,
                                 Consumer<StoredObject> restoreEntity) {
        for (StoredObject object : stored) {
            if (!entityPath.test(object.key().split("/", 4)[3])) {
                continue;
            }
            try {
                restoreEntity.accept(object);
            } catch (RuntimeException e) {
                LOG.warnf(e, "Failed to restore stored Service Bus entity '%s' to the broker",
                        object.key());
            }
        }
    }

    private void restoreQueue(String namespace, StoredObject object) {
        ServiceBusModels.QueueEntity queue =
                fromBytes(object.data(), ServiceBusModels.QueueEntity.class);
        namespaceManager.jolokiaCreateQueue(namespace, queue.name(), queue.requiresSession(),
                queue.lockDurationSeconds(), queue.maxDeliveryCount(),
                new ServiceBusEntityXml.DuplicateDetectionSettings(
                        queue.requiresDuplicateDetection(), queue.duplicateDetectionHistorySeconds()),
                new ServiceBusEntityXml.MessageLifetimeSettings(
                        queue.defaultMessageTtlMillis(), queue.deadLetteringOnMessageExpiration()));
    }

    private void restoreTopic(String namespace, StoredObject object) {
        ServiceBusModels.TopicEntity topic =
                fromBytes(object.data(), ServiceBusModels.TopicEntity.class);
        namespaceManager.jolokiaCreateTopic(namespace, topic.name(), duplicateDetection(topic));
    }

    private void restoreSubscription(String namespace, StoredObject object) {
        ServiceBusModels.SubscriptionEntity sub =
                fromBytes(object.data(), ServiceBusModels.SubscriptionEntity.class);
        String account = object.key().split("/", 3)[1];
        ServiceBusModels.TopicEntity topic = fromBytes(
                store.get(topicKey(account, namespace, sub.topicName())).orElseThrow().data(),
                ServiceBusModels.TopicEntity.class);
        String selector = ServiceBusRuleSelector.forRules(
                loadRules(account, namespace, sub.topicName(), sub.name()));
        provisionSubscription(namespace, topic, sub, selector);
    }

    synchronized Response handleDeleteSubscription(String account, String namespace,
                                               String topicName, String subName) {
        String key = subKey(account, namespace, topicName, subName);
        if (store.get(key).isEmpty()) {
            return notFoundAtom("Subscription not found: " + subName);
        }
        String rulePrefix = rulePrefix(account, namespace, topicName, subName);
        store.scan(k -> k.startsWith(rulePrefix)).forEach(obj -> store.delete(obj.key()));
        store.delete(key);
        try {
            namespaceManager.jolokiaDeleteSubscription(
                    namespace, topicName, subName);
        } catch (Exception e) {
            LOG.warnf(e, "Failed to remove subscription '%s/%s' from Artemis", topicName, subName);
        }
        return Response.ok().build();
    }

    // ── Rule CRUD ─────────────────────────────────────────────────────────────

    private Response handleListRules(String account, String namespace,
                                      String topicName, String subName) {
        if (store.get(subKey(account, namespace, topicName, subName)).isEmpty()) {
            return notFoundAtom("Subscription not found: " + subName);
        }
        List<ServiceBusModels.RuleEntity> rules = loadRules(account, namespace, topicName, subName);
        return Response.ok(ruleFeedXml(namespace, topicName, subName, rules))
                .type(ATOM_XML_CONTENT_TYPE).build();
    }

    private Response handleRuleCrud(AzureRequest req, String account, String namespace,
                                     String topicName, String subName, String ruleName) {
        if (store.get(subKey(account, namespace, topicName, subName)).isEmpty()) {
            return notFoundAtom("Subscription not found: " + subName);
        }
        return switch (req.method()) {
            case "GET"          -> handleGetRule(account, namespace, topicName, subName, ruleName);
            case "PUT", "POST"  -> handlePutRule(req, account, namespace, topicName, subName, ruleName);
            case "DELETE"       -> handleDeleteRule(account, namespace, topicName, subName, ruleName);
            default             -> Response.status(405).build();
        };
    }

    private Response handleGetRule(String account, String namespace,
                                    String topicName, String subName, String ruleName) {
        String key = ruleKey(account, namespace, topicName, subName, ruleName);
        return store.get(key)
                .map(obj -> {
                    ServiceBusModels.RuleEntity rule =
                            fromBytes(obj.data(), ServiceBusModels.RuleEntity.class);
                    return atomEntry(200, ruleEntryXml(namespace, rule));
                })
                .orElseGet(() -> notFoundAtom("Rule not found: " + ruleName));
    }

    /** Creates or updates a rule, then re-applies the compiled selector to the Artemis queue. */
    /**
     * Resolves the rule's stored spelling under the handler's lock, the one {@link #putRule} takes, so a PUT of
     * {@code HIGH} racing one of {@code high} updates one rule rather than storing two.
     */
    private synchronized Response handlePutRule(AzureRequest req, String account, String namespace,
                                                String topicName, String subName, String ruleName) {
        String storedRuleName = storedName(rulePrefix(account, namespace, topicName, subName), ruleName);
        return putRule(account, namespace,
                ServiceBusRuleXml.parseRule(topicName, subName, storedRuleName, readBody(req)));
    }

    /** Stores a parsed rule and re-applies the compiled selector; 400 when it cannot compile or its name is too long. */
    synchronized Response putRule(
            String account, String namespace, ServiceBusModels.RuleEntity rule) {
        String key = ruleKey(account, namespace, rule.topicName(), rule.subscriptionName(), rule.name());
        Optional<StoredObject> previous = store.get(key);
        try {
            if (previous.isEmpty()) {
                ServiceBusEntityXml.checkSubscriptionOrRuleName(rule.name());
            }
            ServiceBusRuleSelector.forRule(rule);
        } catch (IllegalArgumentException e) {
            return badRequestAtom(e.getMessage());
        }

        List<ServiceBusModels.RuleEntity> desiredRules = new ArrayList<>(
                loadRules(account, namespace, rule.topicName(), rule.subscriptionName()));
        desiredRules.removeIf(existing -> existing.name().equals(rule.name()));
        desiredRules.add(rule);
        Response replacement = replaceRules(
                account, namespace, rule.topicName(), rule.subscriptionName(), desiredRules);
        if (replacement.getStatus() / 100 != 2) {
            return replacement;
        }

        return atomEntry(previous.isPresent() ? 200 : 201, ruleEntryXml(namespace, rule));
    }

    /** Stores a new rule as {@link #putRule} does; 409 when the subscription has one of that name, in any case. */
    Response createRule(String account, String namespace, ServiceBusModels.RuleEntity rule) {
        return createUnlessExists(rulePrefix(account, namespace, rule.topicName(), rule.subscriptionName()),
                rule.name(), rule.name(), () -> putRule(account, namespace, rule));
    }

    synchronized Response handleDeleteRule(String account, String namespace,
                                            String topicName, String subName, String ruleName) {
        String key = ruleKey(account, namespace, topicName, subName, ruleName);
        Optional<StoredObject> previous = store.get(key);
        if (previous.isEmpty()) {
            return notFoundAtom("Rule not found: " + ruleName);
        }
        List<ServiceBusModels.RuleEntity> desiredRules = loadRules(account, namespace, topicName, subName)
                .stream()
                .filter(rule -> !rule.name().equals(ruleName))
                .toList();
        return replaceRules(account, namespace, topicName, subName, desiredRules);
    }

    /** Replaces a complete rule set in Artemis before committing matching management state. */
    synchronized Response replaceRules(String account, String namespace,
                                       String topicName, String subName,
                                       List<ServiceBusModels.RuleEntity> rules) {
        Map<String, ServiceBusModels.RuleEntity> desiredByName = new LinkedHashMap<>();
        for (ServiceBusModels.RuleEntity rule : rules) {
            desiredByName.put(rule.name(), rule);
        }
        List<ServiceBusModels.RuleEntity> desiredRules = List.copyOf(desiredByName.values());
        String selector;
        try {
            selector = ServiceBusRuleSelector.forRules(desiredRules);
        } catch (IllegalArgumentException e) {
            return badRequestAtom(e.getMessage());
        }

        String prefix = rulePrefix(account, namespace, topicName, subName);
        List<StoredObject> previousObjects = store.scan(key -> key.startsWith(prefix));
        List<ServiceBusModels.RuleEntity> previousRules = deserializeRules(previousObjects);
        String previousSelector;
        try {
            previousSelector = ServiceBusRuleSelector.forRules(previousRules);
        } catch (IllegalArgumentException e) {
            LOG.errorf(e, "Could not compile stored rules for subscription '%s/%s' in namespace '%s'",
                    topicName, subName, namespace);
            return errorAtom(500, "Failed to read the existing Service Bus rule state");
        }
        if (!applySubscriptionFilter(namespace, topicName, subName, selector)) {
            return errorAtom(500, "Failed to apply rule filter to the Service Bus broker");
        }

        Map<String, StoredObject> desiredObjects = new LinkedHashMap<>();
        for (ServiceBusModels.RuleEntity rule : desiredRules) {
            String key = ruleKey(account, namespace, topicName, subName, rule.name());
            desiredObjects.put(key, toStoredObject(key, rule));
        }
        Set<String> deletedKeys = previousObjects.stream()
                .map(StoredObject::key)
                .filter(key -> !desiredObjects.containsKey(key))
                .collect(Collectors.toUnmodifiableSet());
        try {
            store.apply(StorageBatch.of(desiredObjects, deletedKeys));
        } catch (RuntimeException e) {
            LOG.errorf(e, "Failed to persist rules for subscription '%s/%s' in namespace '%s'",
                    topicName, subName, namespace);
            if (!restoreSubscriptionFilter(namespace, topicName, subName, previousSelector)) {
                LOG.errorf("Could not restore the previous broker filter for subscription '%s/%s' "
                                + "in namespace '%s' after rule storage failed; leaving the broker running "
                                + "to preserve queued messages, but its filter may differ from stored rules",
                        topicName, subName, namespace);
            }
            return errorAtom(500, "Failed to persist the Service Bus rule state");
        }
        desiredRules.forEach(ServiceBusHandler::warnOnActionIgnored);
        return Response.ok().build();
    }

    List<ServiceBusModels.RuleEntity> loadRules(String account, String namespace,
                                                 String topicName, String subName) {
        String prefix = rulePrefix(account, namespace, topicName, subName);
        return deserializeRules(store.scan(key -> key.startsWith(prefix)));
    }

    private List<ServiceBusModels.RuleEntity> deserializeRules(List<StoredObject> objects) {
        return objects.stream()
                .map(obj -> fromBytes(obj.data(), ServiceBusModels.RuleEntity.class))
                .filter(r -> r != null)
                .toList();
    }

    /** Updates an Artemis subscription divert before its matching management state is committed. */
    private boolean applySubscriptionFilter(String namespace, String topicName, String subName,
                                             String selector) {
        try {
            namespaceManager.jolokiaUpdateSubscriptionFilter(namespace, topicName, subName, selector);
            return true;
        } catch (Exception e) {
            LOG.warnf(e, "Failed to update filter of subscription '%s/%s' in Artemis for namespace '%s'",
                    topicName, subName, namespace);
            return false;
        }
    }

    private boolean restoreSubscriptionFilter(String namespace, String topicName, String subName,
                                              String selector) {
        for (int attempt = 1; attempt <= BROKER_ROLLBACK_ATTEMPTS; attempt++) {
            if (applySubscriptionFilter(namespace, topicName, subName, selector)) {
                return true;
            }
            if (attempt < BROKER_ROLLBACK_ATTEMPTS) {
                LOG.warnf("Retrying broker filter rollback for subscription '%s/%s' in namespace "
                                + "'%s' after attempt %d of %d failed",
                        topicName, subName, namespace, attempt, BROKER_ROLLBACK_ATTEMPTS);
            }
        }
        return false;
    }

    private static void warnOnActionIgnored(ServiceBusModels.RuleEntity rule) {
        if (rule.actionSqlExpression() != null && !rule.actionSqlExpression().isBlank()) {
            LOG.warnf("Rule '%s' on subscription '%s/%s' declares a SqlRuleAction (\"%s\"); "
                            + "the emulator stores it but does not apply actions to delivered messages",
                    rule.name(), rule.topicName(), rule.subscriptionName(), rule.actionSqlExpression());
        }
    }

    // ── ATOM XML serialization ────────────────────────────────────────────────

    /** Entry XML carries no {@code <?xml?>} prolog so it can be embedded in feeds; responses prepend it. */
    private String queueEntryXml(String namespace, ServiceBusModels.QueueEntity q) {
        ServiceBusNamespaceManager.MessageCounts counts =
                namespaceManager.getMessageCounts(namespace, q.name());
        return queueEntryXml(namespace, q, counts);
    }

    private String queueEntryXml(
            String namespace,
            ServiceBusModels.QueueEntity q,
            ServiceBusNamespaceManager.MessageCounts counts) {
        String created = ISO8601.format(q.createdAt());
        String updated = ISO8601.format(q.updatedAt());
        return "<entry xmlns=\"http://www.w3.org/2005/Atom\">"
                + "<id>https://localhost/" + namespace + "/queues/" + xmlEsc(q.name()) + "</id>"
                + "<title type=\"text\">" + xmlEsc(q.name()) + "</title>"
                + "<published>" + created + "</published>"
                + "<updated>" + updated + "</updated>"
                + "<content type=\"application/xml\">"
                + queueDescriptionXml(q, counts)
                + "</content>"
                + "</entry>";
    }

    private String queueDescriptionXml(ServiceBusModels.QueueEntity q,
                                       ServiceBusNamespaceManager.MessageCounts counts) {
        String lockDuration = isoDuration(q.lockDurationSeconds());
        return "<QueueDescription xmlns=\"" + SB_NS + "\">"
                + "<MaxSizeInMegabytes>" + q.maxSizeInMegabytes() + "</MaxSizeInMegabytes>"
                + "<DefaultMessageTimeToLive>" + isoDurationMillis(q.defaultMessageTtlMillis())
                + "</DefaultMessageTimeToLive>"
                + "<LockDuration>" + lockDuration + "</LockDuration>"
                + "<MaxDeliveryCount>" + q.maxDeliveryCount() + "</MaxDeliveryCount>"
                + "<RequiresDuplicateDetection>" + q.requiresDuplicateDetection()
                + "</RequiresDuplicateDetection>"
                + "<DuplicateDetectionHistoryTimeWindow>"
                + isoDuration(q.duplicateDetectionHistorySeconds())
                + "</DuplicateDetectionHistoryTimeWindow>"
                + "<RequiresSession>" + q.requiresSession() + "</RequiresSession>"
                + "<DeadLetteringOnMessageExpiration>" + q.deadLetteringOnMessageExpiration()
                + "</DeadLetteringOnMessageExpiration>"
                + metadataXml(q.enableBatchedOperations(), q.autoDeleteOnIdle(), q.userMetadata())
                + "<Status>Active</Status>"
                + "<EntityAvailabilityStatus>Available</EntityAvailabilityStatus>"
                + "<MessageCount>" + counts.total() + "</MessageCount>"
                + runtimeMetadataXml(q.createdAt(), q.updatedAt())
                + countDetailsXml(counts)
                + "</QueueDescription>";
    }

    private String queueFeedXml(String namespace, List<ServiceBusModels.QueueEntity> queues) {
        String now = ISO8601.format(Instant.now());
        Map<String, ServiceBusNamespaceManager.MessageCounts> counts =
                namespaceManager.getMessageCounts(
                        namespace, queues.stream().map(ServiceBusModels.QueueEntity::name).toList());
        StringBuilder sb = new StringBuilder();
        sb.append(XML_PROLOG)
          .append("<feed xmlns=\"http://www.w3.org/2005/Atom\">")
          .append("<title type=\"text\">Queues</title>")
          .append("<id>https://localhost/").append(xmlEsc(namespace)).append("/$Resources/queues</id>")
          .append("<updated>").append(now).append("</updated>");
        for (ServiceBusModels.QueueEntity q : queues) {
            sb.append(queueEntryXml(
                    namespace, q, counts.getOrDefault(q.name(), ServiceBusNamespaceManager.MessageCounts.ZERO)));
        }
        sb.append("</feed>");
        return sb.toString();
    }

    private String topicEntryXml(String namespace, ServiceBusModels.TopicEntity t) {
        String created = ISO8601.format(t.createdAt());
        String updated = ISO8601.format(t.updatedAt());
        return "<entry xmlns=\"http://www.w3.org/2005/Atom\">"
                + "<id>https://localhost/" + xmlEsc(namespace) + "/topics/" + xmlEsc(t.name()) + "</id>"
                + "<title type=\"text\">" + xmlEsc(t.name()) + "</title>"
                + "<published>" + created + "</published>"
                + "<updated>" + updated + "</updated>"
                + "<content type=\"application/xml\">"
                + topicDescriptionXml(t)
                + "</content>"
                + "</entry>";
    }

    private String topicDescriptionXml(ServiceBusModels.TopicEntity t) {
        return "<TopicDescription xmlns=\"" + SB_NS + "\">"
                + "<MaxSizeInMegabytes>" + t.maxSizeInMegabytes() + "</MaxSizeInMegabytes>"
                + "<DefaultMessageTimeToLive>" + isoDurationMillis(t.defaultMessageTtlMillis())
                + "</DefaultMessageTimeToLive>"
                + "<RequiresDuplicateDetection>" + t.requiresDuplicateDetection()
                + "</RequiresDuplicateDetection>"
                + "<DuplicateDetectionHistoryTimeWindow>"
                + isoDuration(t.duplicateDetectionHistorySeconds())
                + "</DuplicateDetectionHistoryTimeWindow>"
                + metadataXml(t.enableBatchedOperations(), t.autoDeleteOnIdle(), t.userMetadata())
                + "<SupportOrdering>" + t.supportOrdering() + "</SupportOrdering>"
                + "<EnableSubscriptionPartitioning>false</EnableSubscriptionPartitioning>"
                + "<IsAnonymousAccessible>false</IsAnonymousAccessible>"
                + "<Status>Active</Status>"
                + "<EntityAvailabilityStatus>Available</EntityAvailabilityStatus>"
                + runtimeMetadataXml(t.createdAt(), t.updatedAt())
                + countDetailsXml(ServiceBusNamespaceManager.MessageCounts.ZERO)
                + "</TopicDescription>";
    }

    private String topicFeedXml(String namespace, List<ServiceBusModels.TopicEntity> topics) {
        String now = ISO8601.format(Instant.now());
        StringBuilder sb = new StringBuilder();
        sb.append(XML_PROLOG)
          .append("<feed xmlns=\"http://www.w3.org/2005/Atom\">")
          .append("<title type=\"text\">Topics</title>")
          .append("<id>https://localhost/").append(xmlEsc(namespace)).append("/$Resources/topics</id>")
          .append("<updated>").append(now).append("</updated>");
        for (ServiceBusModels.TopicEntity t : topics) {
            sb.append(topicEntryXml(namespace, t));
        }
        sb.append("</feed>");
        return sb.toString();
    }

    private String subscriptionEntryXml(String namespace, ServiceBusModels.SubscriptionEntity s) {
        String queueName = s.topicName() + "/Subscriptions/" + s.name();
        ServiceBusNamespaceManager.MessageCounts counts =
                namespaceManager.getMessageCounts(namespace, queueName);
        return subscriptionEntryXml(namespace, s, counts);
    }

    private String subscriptionEntryXml(
            String namespace,
            ServiceBusModels.SubscriptionEntity s,
            ServiceBusNamespaceManager.MessageCounts counts) {
        String created = ISO8601.format(s.createdAt());
        String updated = ISO8601.format(s.updatedAt());
        String lockDuration = isoDuration(s.lockDurationSeconds());
        return "<entry xmlns=\"http://www.w3.org/2005/Atom\">"
                + "<id>https://localhost/" + xmlEsc(namespace) + "/topics/" + xmlEsc(s.topicName())
                + "/subscriptions/" + xmlEsc(s.name()) + "</id>"
                + "<title type=\"text\">" + xmlEsc(s.name()) + "</title>"
                + "<published>" + created + "</published>"
                + "<updated>" + updated + "</updated>"
                + "<content type=\"application/xml\">"
                + subscriptionDescriptionXml(s, lockDuration, counts)
                + "</content>"
                + "</entry>";
    }

    private String subscriptionDescriptionXml(
            ServiceBusModels.SubscriptionEntity s,
            String lockDuration,
            ServiceBusNamespaceManager.MessageCounts counts) {
        return "<SubscriptionDescription xmlns=\"" + SB_NS + "\">"
                + "<LockDuration>" + lockDuration + "</LockDuration>"
                + "<MaxDeliveryCount>" + s.maxDeliveryCount() + "</MaxDeliveryCount>"
                + "<RequiresSession>" + s.requiresSession() + "</RequiresSession>"
                + "<DefaultMessageTimeToLive>" + isoDurationMillis(s.defaultMessageTtlMillis())
                + "</DefaultMessageTimeToLive>"
                + "<DeadLetteringOnMessageExpiration>" + s.deadLetteringOnMessageExpiration()
                + "</DeadLetteringOnMessageExpiration>"
                + "<DeadLetteringOnFilterEvaluationExceptions>true</DeadLetteringOnFilterEvaluationExceptions>"
                + metadataXml(s.enableBatchedOperations(), s.autoDeleteOnIdle(), s.userMetadata())
                + "<Status>Active</Status>"
                + "<EntityAvailabilityStatus>Available</EntityAvailabilityStatus>"
                + "<MessageCount>" + counts.total() + "</MessageCount>"
                + runtimeTimestampsXml(s.createdAt(), s.updatedAt())
                + countDetailsXml(counts)
                + "</SubscriptionDescription>";
    }

    private String subscriptionFeedXml(String namespace, String topicName,
                                        List<ServiceBusModels.SubscriptionEntity> subs) {
        String now = ISO8601.format(Instant.now());
        Map<String, ServiceBusNamespaceManager.MessageCounts> counts =
                namespaceManager.getMessageCounts(namespace, subs.stream()
                        .map(sub -> sub.topicName() + "/Subscriptions/" + sub.name())
                        .toList());
        StringBuilder sb = new StringBuilder();
        sb.append(XML_PROLOG)
          .append("<feed xmlns=\"http://www.w3.org/2005/Atom\">")
          .append("<title type=\"text\">Subscriptions</title>")
          .append("<id>https://localhost/").append(xmlEsc(namespace)).append("/topics/")
          .append(xmlEsc(topicName)).append("/subscriptions</id>")
          .append("<updated>").append(now).append("</updated>");
        for (ServiceBusModels.SubscriptionEntity s : subs) {
            String queueName = s.topicName() + "/Subscriptions/" + s.name();
            sb.append(subscriptionEntryXml(
                    namespace, s,
                    counts.getOrDefault(queueName, ServiceBusNamespaceManager.MessageCounts.ZERO)));
        }
        sb.append("</feed>");
        return sb.toString();
    }

    private String ruleEntryXml(String namespace, ServiceBusModels.RuleEntity rule) {
        String created = ISO8601.format(rule.createdAt());
        return "<entry xmlns=\"http://www.w3.org/2005/Atom\">"
                + "<id>https://localhost/" + xmlEsc(namespace) + "/topics/" + xmlEsc(rule.topicName())
                + "/subscriptions/" + xmlEsc(rule.subscriptionName())
                + "/rules/" + xmlEsc(rule.name()) + "</id>"
                + "<title type=\"text\">" + xmlEsc(rule.name()) + "</title>"
                + "<published>" + created + "</published>"
                + "<updated>" + created + "</updated>"
                + "<content type=\"application/xml\">"
                + ServiceBusRuleXml.ruleDescriptionXml(rule, SB_NS)
                + "</content>"
                + "</entry>";
    }

    private String ruleFeedXml(String namespace, String topicName, String subName,
                                List<ServiceBusModels.RuleEntity> rules) {
        String now = ISO8601.format(Instant.now());
        StringBuilder sb = new StringBuilder();
        sb.append(XML_PROLOG)
          .append("<feed xmlns=\"http://www.w3.org/2005/Atom\">")
          .append("<title type=\"text\">Rules</title>")
          .append("<id>https://localhost/").append(xmlEsc(namespace)).append("/topics/")
          .append(xmlEsc(topicName)).append("/subscriptions/").append(xmlEsc(subName))
          .append("/rules</id>")
          .append("<updated>").append(now).append("</updated>");
        for (ServiceBusModels.RuleEntity rule : rules) {
            sb.append(ruleEntryXml(namespace, rule));
        }
        sb.append("</feed>");
        return sb.toString();
    }

    /** Returns CountDetails in the entity namespace with count children in the 2011/06 namespace. */
    private String countDetailsXml(ServiceBusNamespaceManager.MessageCounts counts) {
        return "<CountDetails xmlns:sb=\"" + SB_COUNT_NS + "\">"
                + "<sb:ActiveMessageCount>" + counts.active() + "</sb:ActiveMessageCount>"
                + "<sb:DeadLetterMessageCount>" + counts.deadLetter() + "</sb:DeadLetterMessageCount>"
                + "<sb:ScheduledMessageCount>0</sb:ScheduledMessageCount>"
                + "<sb:TransferDeadLetterMessageCount>0</sb:TransferDeadLetterMessageCount>"
                + "<sb:TransferMessageCount>0</sb:TransferMessageCount>"
                + "</CountDetails>";
    }

    private String runtimeMetadataXml(Instant createdAt, Instant updatedAt) {
        return "<SizeInBytes>0</SizeInBytes>" + runtimeTimestampsXml(createdAt, updatedAt);
    }

    private String runtimeTimestampsXml(Instant createdAt, Instant updatedAt) {
        return "<CreatedAt>" + ISO8601.format(createdAt) + "</CreatedAt>"
                + "<UpdatedAt>" + ISO8601.format(updatedAt) + "</UpdatedAt>";
    }

    // ── Storage key helpers ───────────────────────────────────────────────────

    static String queuePrefix(String account, String namespace) {
        return "sb/" + account + "/" + namespace + "/queues/";
    }

    static String queueKey(String account, String namespace, String queueName) {
        return queuePrefix(account, namespace) + queueName;
    }

    static String topicPrefix(String account, String namespace) {
        return "sb/" + account + "/" + namespace + "/topics/";
    }

    static String topicKey(String account, String namespace, String topicName) {
        return topicPrefix(account, namespace) + topicName;
    }

    static String subPrefix(String account, String namespace, String topicName) {
        return "sb/" + account + "/" + namespace + "/topics/" + topicName + "/subscriptions/";
    }

    static String subKey(String account, String namespace, String topicName, String subName) {
        return subPrefix(account, namespace, topicName) + subName;
    }

    /**
     * Storage keys are hierarchical: entities directly under a prefix are that prefix's
     * children; deeper paths (e.g. {@code {sub}/rules/{rule}} under a subscription prefix)
     * belong to sub-entities and are excluded from listings.
     */
    private List<StoredObject> scanDirectChildren(String prefix) {
        return store.scan(k -> k.startsWith(prefix) && k.indexOf('/', prefix.length()) < 0);
    }

    /**
     * Service Bus matches queue, topic, subscription and rule names ignoring case and keeps the spelling an entity was
     * created with. Answers the stored spelling of {@code requested} under {@code prefix}: an exact match first (as the
     * AMQP resolver from #761 does), then the entity stored under any other casing, else the name as sent, which is
     * then a create.
     */
    private String storedName(String prefix, String requested) {
        if (store.get(prefix + requested).isPresent()) {
            return requested;
        }
        // Every key under the prefix, not only direct children: a queue name may contain '/'. A child of another
        // entity (a topic's subscriptions) has a longer remainder and never equals the requested name.
        for (StoredObject object : store.scan(k -> k.startsWith(prefix))) {
            String stored = object.key().substring(prefix.length());
            if (stored.equalsIgnoreCase(requested)) {
                return stored;
            }
        }
        return requested;
    }

    /** The single-segment Atom path names a queue or a topic; a GET or DELETE looks at queues first, as before. */
    private String storedQueueOrTopicName(String account, String namespace, String requested) {
        String queue = storedName(queuePrefix(account, namespace), requested);
        if (store.get(queueKey(account, namespace, queue)).isPresent()) {
            return queue;
        }
        return storedName(topicPrefix(account, namespace), requested);
    }

    static String rulePrefix(String account, String namespace, String topicName, String subName) {
        return subKey(account, namespace, topicName, subName) + "/rules/";
    }

    static String ruleKey(String account, String namespace, String topicName,
                                   String subName, String ruleName) {
        return rulePrefix(account, namespace, topicName, subName) + ruleName;
    }

    // ── Utility helpers ───────────────────────────────────────────────────────

    /**
     * Returns the first running namespace for this account (if any).
     * In practice there will only be one namespace active at a time.
     */
    private Optional<String> resolveActiveNamespace() {
        if (namespaceManager.listNamespaces().isEmpty()) {
            lazyStartNamespace(DEFAULT_NAMESPACE);
        }
        return namespaceManager.listNamespaces().keySet().stream().findFirst();
    }

    private synchronized void lazyStartNamespace(String name) {
        if (namespaceManager.getNamespace(name).isPresent()) return;
        EmulatorConfig.ServiceBusConfig sb = config.services().serviceBus();
        if (sb.mocked()) {
            namespaceManager.startMockedNamespace(name);
            return;
        }
        try {
            namespaceManager.startNamespace(name, sb.amqpPort(), sb.amqpTlsPort());
        } catch (Exception e) {
            LOG.errorf(e, "Failed to lazily start Service Bus namespace '%s'", name);
        }
    }

    private void appendNamespaceJson(AzureRequest req, StringBuilder sb, String name,
                                     ServiceBusNamespaceManager.NamespaceState state) {
        String certPem = state.tlsCertPem() != null
                ? state.tlsCertPem().replace("\r", "").replace("\n", "\\n").replace("\"", "\\\"")
                : "";
        sb.append("{\"name\":\"").append(name).append("\"")
          .append(",\"amqpPort\":").append(state.amqpPort())
          .append(",\"amqpsPort\":").append(state.amqpsPort())
          .append(",\"amqpHostPort\":").append(state.amqpHostPort())
          .append(",\"amqpsHostPort\":").append(state.amqpsHostPort())
          .append(",\"tlsCertPem\":\"").append(certPem).append("\"")
          .append(",\"mocked\":").append(state.mocked());
        if (arm != null) {
            arm.namespaceArmId(req, name).ifPresent(id -> sb.append(",\"managementPlane\":\"arm\",\"armId\":")
                    .append(MAPPER.writeValueAsString(id)));
        }
        sb.append("}");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseJsonBody(AzureRequest req) {
        try {
            if (req.bodyStream() != null && req.bodyStream().available() > 0) {
                return MAPPER.readValue(req.bodyStream(), Map.class);
            }
        } catch (Exception ignored) {
        }
        return Map.of();
    }

    private static String readBody(AzureRequest req) {
        try {
            InputStream is = req.bodyStream();
            if (is == null) return "";
            byte[] bytes = is.readAllBytes();
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException | JacksonException e) {
            return "";
        }
    }

    private static int toInt(Object value) {
        if (value instanceof Number n) return n.intValue();
        return Integer.parseInt(value.toString());
    }

    /** Converts seconds to an ISO 8601 duration string, e.g. 60 → "PT1M", 90 → "PT1M30S". */
    private static String isoDuration(long seconds) {
        if (seconds < 60) return "PT" + seconds + "S";
        long minutes = seconds / 60;
        long secs = seconds % 60;
        if (secs == 0) return "PT" + minutes + "M";
        return "PT" + minutes + "M" + secs + "S";
    }

    private static String isoDurationMillis(long millis) {
        if (millis == ServiceBusEntityXml.DEFAULT_MESSAGE_TTL_MILLIS) {
            return "P14D";
        }
        return Duration.ofMillis(millis).toString();
    }

    /**
     * The stored descriptive settings; {@code null} components (entities stored before these were
     * kept) render as the Azure defaults.
     */
    private static String metadataXml(Boolean enableBatchedOperations, String autoDeleteOnIdle,
                                      String userMetadata) {
        return "<EnableBatchedOperations>" + (enableBatchedOperations == null || enableBatchedOperations)
                + "</EnableBatchedOperations>"
                + "<AutoDeleteOnIdle>"
                + (autoDeleteOnIdle == null
                        ? ServiceBusEntityXml.EntityMetadata.DEFAULT_AUTO_DELETE_ON_IDLE
                        : xmlEsc(autoDeleteOnIdle))
                + "</AutoDeleteOnIdle>"
                + (userMetadata == null ? "" : "<UserMetadata>" + xmlEsc(userMetadata) + "</UserMetadata>");
    }

    /** Minimal XML attribute/content escaping. */
    private static String xmlEsc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    private <T> StoredObject toStoredObject(String key, T value) {
        try {
            byte[] data = MAPPER.writeValueAsBytes(value);
            return new StoredObject(key, data, Map.of(), Instant.now(), key);
        } catch (Exception e) {
            throw new RuntimeException("Failed to serialize entity", e);
        }
    }

    private <T> T fromBytes(byte[] data, Class<T> type) {
        try {
            return MAPPER.readValue(data, type);
        } catch (Exception e) {
            LOG.warnf(e, "Failed to deserialize entity of type %s", type.getSimpleName());
            return null;
        }
    }

    private Response namespaceNotStarted(String namespace) {
        return Response.status(404)
                .entity("{\"error\":\"Service Bus namespace '" + namespace + "' is not running. "
                        + "Start it first via PUT /namespaces/" + namespace + "\"}")
                .type("application/json").build();
    }

    private static Response notFound(String message) {
        return Response.status(Response.Status.NOT_FOUND)
                .entity("{\"error\":\"" + message + "\"}")
                .type("application/json").build();
    }

    /** Wraps a prolog-free {@code <entry>} into a standalone ATOM response. */
    private static Response atomEntry(int status, String entryXml) {
        return Response.status(status).entity(XML_PROLOG + entryXml)
                .type(ATOM_XML_CONTENT_TYPE).build();
    }

    private static Response errorAtom(int status, String message) {
        return Response.status(status)
                .entity(XML_PROLOG
                        + "<Error><Code>" + status + "</Code><Detail>" + xmlEsc(message) + "</Detail></Error>")
                .type(ATOM_XML_CONTENT_TYPE).build();
    }

    private static Response badRequestAtom(String message) {
        return errorAtom(400, message);
    }

    private static Response fixedSettingChanged(String property, String entityKind) {
        return badRequestAtom("The value for the " + property + " property of an existing "
                + entityKind + " cannot be changed.");
    }

    private static Response notFoundAtom(String message) {
        return errorAtom(404, message);
    }

    /** Wipes all Service Bus data — used by {@code POST /_floci/state/reset}. */
    public void clear() {
        store.clear();
    }
}
