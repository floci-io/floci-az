package io.floci.az.services.servicebus;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.JacksonConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Applies a declarative Service Bus topology at startup from the official emulator's
 * {@code Config.json} format ({@link ServiceBusTopologyFile}). Entities are created through
 * the same {@link ServiceBusHandler} paths the management API uses, so validation, storage,
 * and Artemis provisioning behave exactly as if an SDK had created them.
 *
 * <p>Rule semantics match the official emulator: valid declarations replace the full rule set
 * atomically and remove the implicit {@code $Default} TrueFilter. A rejected reload leaves an
 * existing subscription unchanged, while a new subscription keeps only valid declarations.
 *
 * <p>Loading is best-effort and never fails startup: an unreadable file is skipped with an
 * {@code ERROR}, an invalid entity is skipped with an {@code ERROR} while the rest of the
 * topology still loads.
 */
@ApplicationScoped
public class ServiceBusTopologyLoader {

    /** Mount path used by the official Service Bus emulator (and targeted by .NET Aspire). */
    static final String OFFICIAL_CONFIG_PATH = "/ServiceBus_Emulator/ConfigFiles/Config.json";

    /** Account the SDK spec paths dispatch under (see {@code AzureRoutingFilter}). */
    private static final String ACCOUNT = "devstoreaccount1";
    private static final String DEFAULT_RULE = "$Default";

    private static final Logger LOG = Logger.getLogger(ServiceBusTopologyLoader.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /** Per-load application counters, local to one {@link #load()} call. */
    private static final class Tally {
        int namespaces;
        int queues;
        int topics;
        int subscriptions;
        int rules;
    }

    private final EmulatorConfig config;
    private final ServiceBusHandler handler;
    private final ServiceBusNamespaceManager namespaceManager;

    @Inject
    public ServiceBusTopologyLoader(EmulatorConfig config,
                                     ServiceBusHandler handler,
                                     ServiceBusNamespaceManager namespaceManager) {
        this.config = config;
        this.handler = handler;
        this.namespaceManager = namespaceManager;
    }

    /**
     * Loads configured topology when present.
     *
     * @return {@code true} when a topology file was discovered, including an invalid file that
     *         was logged and skipped; {@code false} when no file was discovered
     */
    public boolean load() {
        Path file = resolveFile();
        if (file == null) {
            return false;
        }
        ServiceBusTopologyFile.Root root;
        try {
            root = MAPPER.readValue(Files.readAllBytes(file), ServiceBusTopologyFile.Root.class);
        } catch (Exception e) {
            LOG.errorf(e, "Could not parse Service Bus topology file '%s' — no topology loaded", file);
            return true;
        }
        List<ServiceBusTopologyFile.Namespace> namespaces =
                root == null || root.userConfig() == null || root.userConfig().namespaces() == null
                        ? List.of()
                        : root.userConfig().namespaces();
        if (namespaces.isEmpty()) {
            LOG.warnf("Service Bus topology file '%s' declares no namespaces", file);
            return true;
        }

        Tally tally = new Tally();
        boolean configuredPortsAvailable = true;
        for (ServiceBusTopologyFile.Namespace namespace : namespaces) {
            if (namespace == null || namespace.name() == null || namespace.name().isBlank()) {
                LOG.error("Skipping a Service Bus topology namespace without a Name");
                continue;
            }
            boolean useConfiguredPorts = configuredPortsAvailable;
            NamespaceStartResult startResult = startNamespace(namespace, useConfiguredPorts);
            if (!startResult.started()) {
                if (useConfiguredPorts && !startResult.portsReleased()) {
                    configuredPortsAvailable = false;
                }
                continue;
            }
            configuredPortsAvailable = false;
            tally.namespaces++;
            applyNamespace(namespace, tally);
        }
        LOG.infov("Loaded Service Bus topology from {0}: {1} namespace(s), {2} queue(s), "
                        + "{3} topic(s), {4} subscription(s), {5} rule(s)",
                file, tally.namespaces, tally.queues, tally.topics, tally.subscriptions, tally.rules);
        return true;
    }

    private Path resolveFile() {
        Optional<String> configured = config.services().serviceBus().topologyFile();
        if (configured.isPresent() && !configured.get().isBlank()) {
            Path path = Path.of(configured.get());
            if (!Files.isRegularFile(path)) {
                LOG.errorf("Configured Service Bus topology file '%s' does not exist", path);
                return null;
            }
            return path;
        }
        Path official = Path.of(OFFICIAL_CONFIG_PATH);
        return Files.isRegularFile(official) ? official : null;
    }

    /**
     * The first namespace binds the configured AMQP host ports; further namespaces (the
     * official emulator supports only one) get dynamic ports so they don't collide.
     */
    private NamespaceStartResult startNamespace(
            ServiceBusTopologyFile.Namespace namespace, boolean useConfiguredPorts) {
        String name = namespace.name();
        if (namespaceManager.getNamespace(name).isPresent()) {
            return new NamespaceStartResult(true, false);
        }
        EmulatorConfig.ServiceBusConfig sb = config.services().serviceBus();
        if (sb.mocked()) {
            namespaceManager.startMockedNamespace(name);
            return new NamespaceStartResult(true, false);
        }
        try {
            namespaceManager.startNamespace(name,
                    useConfiguredPorts ? sb.amqpPort() : 0,
                    useConfiguredPorts ? sb.amqpTlsPort() : 0,
                    maxDeliveryCounts(namespace, sb.maxDeliveryCount()));
            return new NamespaceStartResult(true, false);
        } catch (Exception e) {
            LOG.errorf(e, "Could not start Service Bus namespace '%s' from the topology file", name);
            namespaceManager.recordStartFailure(name, e);
            boolean portsReleased = e instanceof ServiceBusNamespaceManager.NamespaceStartException startError
                    && startError.portsReleased();
            return new NamespaceStartResult(false, portsReleased);
        }
    }

    private record NamespaceStartResult(boolean started, boolean portsReleased) {}

    /**
     * Max delivery count of every queue and subscription queue the namespace declares. An entity
     * without a name or with invalid settings is left out: applying it reports the error.
     */
    private static Map<String, Integer> maxDeliveryCounts(
            ServiceBusTopologyFile.Namespace namespace, int defaultCount) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (ServiceBusTopologyFile.Queue queue : orEmpty(namespace.queues())) {
            if (queue != null && hasValue(queue.name())) {
                putMaxDeliveryCount(counts, queue.name(), queue.properties(), defaultCount);
            }
        }
        for (ServiceBusTopologyFile.Topic topic : orEmpty(namespace.topics())) {
            if (topic == null || !hasValue(topic.name())) {
                continue;
            }
            for (ServiceBusTopologyFile.Subscription subscription : orEmpty(topic.subscriptions())) {
                if (subscription != null && hasValue(subscription.name())) {
                    putMaxDeliveryCount(counts, topic.name() + "/Subscriptions/" + subscription.name(),
                            subscription.properties(), defaultCount);
                }
            }
        }
        return counts;
    }

    private static void putMaxDeliveryCount(
            Map<String, Integer> counts, String queueName,
            ServiceBusTopologyFile.EntityProperties declared, int defaultCount) {
        try {
            Integer count = delivery(properties(declared)).maxDeliveryCount();
            counts.putIfAbsent(queueName, count == null ? defaultCount : count);
        } catch (IllegalArgumentException e) {
            LOG.debugf("Not declaring settings for invalid topology entity '%s': %s",
                    queueName, e.getMessage());
        }
    }

    private void applyNamespace(ServiceBusTopologyFile.Namespace namespace, Tally tally) {
        for (ServiceBusTopologyFile.Queue queue : orEmpty(namespace.queues())) {
            if (hasName("queue", queue == null ? null : queue.name()) && applyQueue(namespace.name(), queue)) {
                tally.queues++;
            }
        }
        for (ServiceBusTopologyFile.Topic topic : orEmpty(namespace.topics())) {
            if (!hasName("topic", topic == null ? null : topic.name())) {
                continue;
            }
            if (applyTopic(namespace.name(), topic)) {
                tally.topics++;
                for (ServiceBusTopologyFile.Subscription subscription : orEmpty(topic.subscriptions())) {
                    if (hasName("subscription", subscription == null ? null : subscription.name())
                            && applySubscription(namespace.name(), topic.name(), subscription, tally)) {
                        tally.subscriptions++;
                    }
                }
            }
        }
    }

    private boolean applyQueue(String namespace, ServiceBusTopologyFile.Queue queue) {
        ServiceBusTopologyFile.EntityProperties p = properties(queue.properties());
        warnOnForwarding("queue", queue.name(), p);
        try {
            Response response = handler.handleCreateQueue(ACCOUNT, namespace, queue.name(),
                    Boolean.TRUE.equals(p.requiresSession()),
                    duplicateDetection(p), lifetime(p), delivery(p));
            return succeeded("queue", queue.name(), response);
        } catch (IllegalArgumentException e) {
            LOG.errorf("Skipping topology queue '%s': %s", queue.name(), e.getMessage());
            return false;
        }
    }

    private boolean applyTopic(String namespace, ServiceBusTopologyFile.Topic topic) {
        ServiceBusTopologyFile.EntityProperties p = properties(topic.properties());
        try {
            Response response = handler.handleCreateTopic(ACCOUNT, namespace, topic.name(),
                    duplicateDetection(p), lifetime(p));
            return succeeded("topic", topic.name(), response);
        } catch (IllegalArgumentException e) {
            LOG.errorf("Skipping topology topic '%s': %s", topic.name(), e.getMessage());
            return false;
        }
    }

    private boolean applySubscription(String namespace, String topicName,
                                       ServiceBusTopologyFile.Subscription subscription, Tally tally) {
        ServiceBusTopologyFile.EntityProperties p = properties(subscription.properties());
        String path = topicName + "/" + subscription.name();
        warnOnForwarding("subscription", path, p);
        RulePlan rulePlan = prepareRules(topicName, subscription);
        ServiceBusModels.RuleEntity initialRule = rulePlan.desiredRules().isEmpty()
                ? ServiceBusModels.RuleEntity.trueFilter(topicName, subscription.name(), DEFAULT_RULE)
                : rulePlan.desiredRules().getFirst();
        boolean created;
        try {
            Response response = handler.handleCreateSubscription(ACCOUNT, namespace,
                    topicName, subscription.name(), Boolean.TRUE.equals(p.requiresSession()),
                    lifetime(p), delivery(p), initialRule);
            if (!succeeded("subscription", path, response)) {
                return false;
            }
            created = response.getStatus() == 201;
        } catch (IllegalArgumentException e) {
            LOG.errorf("Skipping topology subscription '%s': %s", path, e.getMessage());
            return false;
        }

        RuleReconcileResult result = reconcileRules(
                namespace, topicName, subscription.name(), created, rulePlan);
        tally.rules += result.appliedRules();
        return result.succeeded();
    }

    private RulePlan prepareRules(String topicName,
                                  ServiceBusTopologyFile.Subscription subscription) {
        List<ServiceBusTopologyFile.Rule> declaredRules = orEmpty(subscription.rules());
        List<ServiceBusModels.RuleEntity> desiredRules = new ArrayList<>();
        boolean rejected = false;

        if (declaredRules.isEmpty()) {
            desiredRules.add(ServiceBusModels.RuleEntity.trueFilter(
                    topicName, subscription.name(), DEFAULT_RULE));
        } else {
            for (ServiceBusTopologyFile.Rule rule : declaredRules) {
                if (!hasName("rule", rule == null ? null : rule.name())) {
                    rejected = true;
                    continue;
                }
                String path = topicName + "/" + subscription.name() + "/" + rule.name();
                try {
                    ServiceBusModels.RuleEntity entity = toRuleEntity(
                            topicName, subscription.name(), rule);
                    ServiceBusRuleSelector.forRule(entity);
                    desiredRules.add(entity);
                } catch (IllegalArgumentException e) {
                    rejected = true;
                    LOG.errorf("Skipping topology rule '%s': %s", path, e.getMessage());
                }
            }
        }

        return new RulePlan(declaredRules.isEmpty(), List.copyOf(desiredRules), rejected);
    }

    private RuleReconcileResult reconcileRules(String namespace, String topicName,
                                                String subscriptionName,
                                                boolean subscriptionCreated,
                                                RulePlan rulePlan) {
        if (rulePlan.rejected() && !subscriptionCreated) {
            LOG.warnf("Keeping existing topology rules for '%s/%s' because its replacement "
                            + "contains a rejected rule",
                    topicName, subscriptionName);
            return RuleReconcileResult.success(0);
        }
        boolean keepingImplicitDefault = rulePlan.rejected() && rulePlan.desiredRules().isEmpty();
        List<ServiceBusModels.RuleEntity> desiredRules = rulePlan.desiredRules();
        if (keepingImplicitDefault) {
            LOG.warnf("Keeping the implicit $Default rule for new subscription '%s/%s' because "
                            + "every declared rule was rejected",
                    topicName, subscriptionName);
            desiredRules = List.of(ServiceBusModels.RuleEntity.trueFilter(
                    topicName, subscriptionName, DEFAULT_RULE));
        }

        String path = topicName + "/" + subscriptionName;
        Response response = handler.replaceRules(
                ACCOUNT, namespace, topicName, subscriptionName, desiredRules);
        if (!succeeded("rules", path, response)) {
            return RuleReconcileResult.failure();
        }
        int appliedRules = rulePlan.declaredRulesEmpty() || keepingImplicitDefault
                ? 0
                : rulePlan.desiredRules().size();
        return RuleReconcileResult.success(appliedRules);
    }

    private record RulePlan(boolean declaredRulesEmpty,
                            List<ServiceBusModels.RuleEntity> desiredRules,
                            boolean rejected) {}

    private record RuleReconcileResult(boolean succeeded, int appliedRules) {

        private static RuleReconcileResult success(int appliedRules) {
            return new RuleReconcileResult(true, appliedRules);
        }

        private static RuleReconcileResult failure() {
            return new RuleReconcileResult(false, 0);
        }
    }

    static ServiceBusModels.RuleEntity toRuleEntity(String topicName, String subName,
                                                     ServiceBusTopologyFile.Rule rule) {
        ServiceBusTopologyFile.RuleProperties p = rule.properties();
        if (p == null || p.filterType() == null || p.filterType().isBlank()) {
            throw new IllegalArgumentException("FilterType is required");
        }
        String type = p.filterType().trim();
        String actionSql = p.action() == null ? null : p.action().sqlExpression();

        if ("Correlation".equalsIgnoreCase(type) || "CorrelationFilter".equalsIgnoreCase(type)) {
            ServiceBusTopologyFile.CorrelationFilter filter = p.correlationFilter() == null
                    ? ServiceBusTopologyFile.CorrelationFilter.EMPTY
                    : p.correlationFilter();
            Map<String, String> properties = new LinkedHashMap<>();
            Map<String, String> propertyTypes = new LinkedHashMap<>();
            if (filter.properties() != null) {
                filter.properties().forEach((key, value) -> {
                    properties.put(key, String.valueOf(value));
                    // Mirror the XML path's xsi:type tagging so typed application
                    // properties compare with their declared type in the selector.
                    if (value instanceof Boolean) {
                        propertyTypes.put(key, "boolean");
                    } else if (value instanceof Integer || value instanceof Long) {
                        propertyTypes.put(key, "long");
                    } else if (value instanceof Number) {
                        propertyTypes.put(key, "double");
                    }
                });
            }
            return new ServiceBusModels.RuleEntity(topicName, subName, rule.name(),
                    "CorrelationFilter", null, filter.correlationId(), filter.messageId(),
                    filter.to(), filter.replyTo(), filter.label(), filter.sessionId(),
                    filter.replyToSessionId(), filter.contentType(), properties, propertyTypes,
                    actionSql, Instant.now());
        }
        if ("Sql".equalsIgnoreCase(type) || "SqlFilter".equalsIgnoreCase(type)) {
            String expression = p.sqlFilter() == null ? null : p.sqlFilter().sqlExpression();
            if (expression == null || expression.isBlank()) {
                throw new IllegalArgumentException(
                        "SqlFilter.SqlExpression is required for FilterType 'Sql'");
            }
            return new ServiceBusModels.RuleEntity(topicName, subName, rule.name(),
                    "SqlFilter", expression, null, null, null, null, null, null, null, null,
                    Map.of(), Map.of(), actionSql, Instant.now());
        }
        throw new IllegalArgumentException("Unsupported FilterType '" + type + "'");
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static ServiceBusTopologyFile.EntityProperties properties(
            ServiceBusTopologyFile.EntityProperties properties) {
        return properties == null ? ServiceBusTopologyFile.EntityProperties.EMPTY : properties;
    }

    private static ServiceBusEntityXml.DuplicateDetectionSettings duplicateDetection(
            ServiceBusTopologyFile.EntityProperties p) {
        return ServiceBusEntityXml.duplicateDetectionOf(
                Boolean.TRUE.equals(p.requiresDuplicateDetection()),
                p.duplicateDetectionHistoryTimeWindow());
    }

    private static ServiceBusEntityXml.MessageLifetimeSettings lifetime(
            ServiceBusTopologyFile.EntityProperties p) {
        return ServiceBusEntityXml.messageLifetimeOf(
                p.defaultMessageTimeToLive(),
                Boolean.TRUE.equals(p.deadLetteringOnMessageExpiration()));
    }

    private static ServiceBusEntityXml.DeliverySettings delivery(
            ServiceBusTopologyFile.EntityProperties p) {
        return ServiceBusEntityXml.deliveryOf(p.maxDeliveryCount(), p.lockDuration());
    }

    private static void warnOnForwarding(String kind, String name,
                                          ServiceBusTopologyFile.EntityProperties p) {
        if (hasValue(p.forwardTo()) || hasValue(p.forwardDeadLetteredMessagesTo())) {
            LOG.warnf("Topology %s '%s' declares ForwardTo/ForwardDeadLetteredMessagesTo; "
                    + "auto-forwarding is not emulated and the setting is ignored", kind, name);
        }
    }

    private static boolean hasValue(String value) {
        return value != null && !value.isBlank();
    }

    private static boolean hasName(String kind, String name) {
        if (name == null || name.isBlank()) {
            LOG.errorf("Skipping a Service Bus topology %s without a Name", kind);
            return false;
        }
        return true;
    }

    private static boolean succeeded(String kind, String name, Response response) {
        if (response.getStatus() / 100 == 2) {
            return true;
        }
        LOG.errorf("Could not apply topology %s '%s' (HTTP %d): %s",
                kind, name, response.getStatus(), response.getEntity());
        return false;
    }

    private static <T> List<T> orEmpty(List<T> list) {
        return list == null ? List.of() : list;
    }
}
