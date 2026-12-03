package io.floci.az.services.servicebus;

import io.floci.az.core.AmqpManagementReply;
import io.floci.az.services.servicebus.ServiceBusModels.RuleEntity;
import io.floci.az.services.servicebus.ServiceBusModels.SubscriptionEntity;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.apache.qpid.proton.amqp.DescribedType;
import org.apache.qpid.proton.amqp.Symbol;
import org.apache.qpid.proton.amqp.UnsignedLong;
import org.apache.qpid.proton.amqp.messaging.AmqpValue;
import org.apache.qpid.proton.message.Message;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Answers the AMQP rule operations of a subscription ({@code com.microsoft:add-rule},
 * {@code remove-rule} and {@code enumerate-rules}), which {@code ServiceBusRuleManager} sends with
 * Listen rights only.
 *
 * <p>The rules are the ones the Atom and ARM management planes and the topology file keep: reads
 * and writes go through {@link ServiceBusEntities}, so a rule added here is stored and compiled to
 * the subscription's broker filter exactly as one created over HTTP. One
 * {@link ServiceBusRuleResponder} per running broker carries the requests and replies.
 *
 * <p>Wire format: <a href="https://learn.microsoft.com/azure/service-bus-messaging/service-bus-amqp-request-response#rule-operations">
 * rule operations</a>. The descriptor codes are the ones the Azure SDKs decode, which differ from
 * the table in that page for the filters.
 */
@ApplicationScoped
public class ServiceBusRuleOperations {

    private static final Logger LOG = Logger.getLogger(ServiceBusRuleOperations.class);

    static final String ADD_RULE = "com.microsoft:add-rule";
    static final String REMOVE_RULE = "com.microsoft:remove-rule";
    static final String ENUMERATE_RULES = "com.microsoft:enumerate-rules";

    static final UnsignedLong RULE_DESCRIPTION = UnsignedLong.valueOf(0x0000013700000004L);
    static final UnsignedLong SQL_FILTER = UnsignedLong.valueOf(0x000001370000006L);
    static final UnsignedLong TRUE_FILTER = UnsignedLong.valueOf(0x000001370000007L);
    static final UnsignedLong FALSE_FILTER = UnsignedLong.valueOf(0x000001370000008L);
    static final UnsignedLong CORRELATION_FILTER = UnsignedLong.valueOf(0x000001370000009L);
    static final UnsignedLong EMPTY_RULE_ACTION = UnsignedLong.valueOf(0x0000013700000005L);
    static final UnsignedLong SQL_RULE_ACTION = UnsignedLong.valueOf(0x0000013700000006L);
    private static final int SQL_COMPATIBILITY_LEVEL = 20;

    private static final Symbol NOT_FOUND = Symbol.valueOf("amqp:not-found");
    private static final Symbol ALREADY_EXISTS = Symbol.valueOf("com.microsoft:entity-already-exists");
    private static final Symbol ARGUMENT_ERROR = Symbol.valueOf("com.microsoft:argument-error");
    private static final Symbol INTERNAL_ERROR = Symbol.valueOf("amqp:internal-error");
    private static final Symbol NOT_IMPLEMENTED = Symbol.valueOf("amqp:not-implemented");

    private static final String SUBSCRIPTIONS_SEGMENT = "/subscriptions/";
    private static final String MANAGEMENT_SUFFIX = "/$management";

    private final ServiceBusEntities entities;
    private final ServiceBusNamespaceManager namespaces;
    private final Map<String, ServiceBusRuleResponder> responders = new ConcurrentHashMap<>();

    @Inject
    public ServiceBusRuleOperations(ServiceBusEntities entities, ServiceBusNamespaceManager namespaces) {
        this.entities = entities;
        this.namespaces = namespaces;
    }

    void onBrokerStarted(@Observes ServiceBusBrokerStarted started) {
        String namespace = started.namespace();
        namespaces.getNamespace(namespace).ifPresent(state -> {
            // The AMQP endpoint floci-az reaches the broker on, as ServiceBusArmService builds it.
            ServiceBusRuleResponder responder = new ServiceBusRuleResponder(
                    state.jolokiaHost(), state.amqpPort(), request -> replyTo(namespace, request));
            responder.start();
            ServiceBusRuleResponder previous = responders.put(namespace, responder);
            if (previous != null) {
                previous.stop();
            }
        });
        // shortcut: a deleted namespace's responder retries until the next broker start, when it is stopped here.
        responders.keySet().removeIf(name -> {
            if (namespaces.getNamespace(name).isPresent()) {
                return false;
            }
            responders.get(name).stop();
            return true;
        });
    }

    @PreDestroy
    void stopAll() {
        responders.values().forEach(ServiceBusRuleResponder::stop);
        responders.clear();
    }

    Message replyTo(String namespace, Message request) {
        String operation = AmqpManagementReply.operation(request);
        try {
            Optional<SubscriptionEntity> subscription = subscription(namespace, replyAddress(request));
            if (subscription.isEmpty()) {
                return error(request, 404, "The messaging entity was not found.", NOT_FOUND);
            }
            Map<?, ?> body = body(request);
            return switch (operation) {
                case ADD_RULE -> addRule(namespace, subscription.get(), request, body);
                case REMOVE_RULE -> removeRule(namespace, subscription.get(), request, body);
                case ENUMERATE_RULES -> enumerateRules(namespace, subscription.get(), request, body);
                default -> error(request, 501,
                        "floci-az does not implement the operation '" + operation + "'", NOT_IMPLEMENTED);
            };
        } catch (IllegalArgumentException e) {
            return error(request, 400, e.getMessage(), ARGUMENT_ERROR);
        } catch (ServiceBusEntities.Refused e) {
            return error(request, e.status(), e.getMessage(), e.status() == 400 ? ARGUMENT_ERROR : INTERNAL_ERROR);
        } catch (RuntimeException e) {
            LOG.errorf(e, "Could not answer the Service Bus rule request '%s'", operation);
            return error(request, 500, "Internal Server Error", INTERNAL_ERROR);
        }
    }

    private Message addRule(String namespace, SubscriptionEntity subscription, Message request, Map<?, ?> body) {
        String name = requiredString(body, "rule-name");
        if (!(body.get("rule-description") instanceof Map<?, ?> description)) {
            throw new IllegalArgumentException("The add-rule request is missing 'rule-description'.");
        }
        if (entities.rule(namespace, subscription.topicName(), subscription.name(), name).isPresent()) {
            return error(request, 409, "The messaging entity '" + name + "' already exists.", ALREADY_EXISTS);
        }
        entities.putRule(namespace, toRule(subscription, name, description));
        return AmqpManagementReply.toEntityRequest(request, 200, "OK", null);
    }

    private Message removeRule(String namespace, SubscriptionEntity subscription, Message request, Map<?, ?> body) {
        String name = requiredString(body, "rule-name");
        if (!entities.deleteRule(namespace, subscription.topicName(), subscription.name(), name)) {
            return error(request, 404, "The messaging entity '" + name + "' was not found.", NOT_FOUND);
        }
        return AmqpManagementReply.toEntityRequest(request, 200, "OK", null);
    }

    private Message enumerateRules(String namespace, SubscriptionEntity subscription, Message request,
                                   Map<?, ?> body) {
        int skip = Math.max(0, intValue(body.get("skip"), 0));
        int top = Math.max(0, intValue(body.get("top"), Integer.MAX_VALUE));
        List<Map<String, Object>> page = entities.rules(namespace, subscription.topicName(), subscription.name())
                .stream()
                .sorted(Comparator.comparing(RuleEntity::createdAt, Comparator.nullsFirst(Comparator.naturalOrder()))
                        .thenComparing(RuleEntity::name))
                .skip(skip)
                .limit(top)
                .map(rule -> Map.<String, Object>of("rule-description", describe(rule)))
                .toList();
        if (page.isEmpty()) {
            return AmqpManagementReply.toEntityRequest(request, 204, "No Content", null);
        }
        Message reply = AmqpManagementReply.toEntityRequest(request, 200, "OK", null);
        reply.setBody(new AmqpValue(Map.of("rules", page)));
        return reply;
    }

    // ── Request decoding ─────────────────────────────────────────────────────

    private static String replyAddress(Message request) {
        Object address = request.getApplicationProperties().getValue().get(ServiceBusRuleResponder.REPLY_ADDRESS_PROPERTY);
        return address == null ? "" : address.toString();
    }

    private Optional<SubscriptionEntity> subscription(String namespace, String address) {
        int segment = address.toLowerCase(Locale.ROOT).indexOf(SUBSCRIPTIONS_SEGMENT);
        if (segment <= 0 || !address.endsWith(MANAGEMENT_SUFFIX)) {
            return Optional.empty();
        }
        String topic = address.substring(address.startsWith("/") ? 1 : 0, segment);
        String subscription = address.substring(segment + SUBSCRIPTIONS_SEGMENT.length(),
                address.length() - MANAGEMENT_SUFFIX.length());
        return entities.topic(namespace, topic)
                .flatMap(stored -> entities.subscription(namespace, stored.name(), subscription));
    }

    private static Map<?, ?> body(Message request) {
        if (request.getBody() instanceof AmqpValue value && value.getValue() instanceof Map<?, ?> map) {
            return normalizeKeys(map);
        }
        throw new IllegalArgumentException("The request body must be an AMQP map.");
    }

    /** Map keys as strings: the Java SDK sends strings, a hand-made client may send symbols. */
    private static Map<String, Object> normalizeKeys(Map<?, ?> map) {
        Map<String, Object> normalized = new LinkedHashMap<>();
        map.forEach((key, value) -> normalized.put(String.valueOf(key), value));
        return normalized;
    }

    private static String requiredString(Map<?, ?> map, String key) {
        Object value = map.get(key);
        if (value == null || value.toString().isBlank()) {
            throw new IllegalArgumentException("The request is missing '" + key + "'.");
        }
        return value.toString();
    }

    private static int intValue(Object value, int absent) {
        if (value == null) {
            return absent;
        }
        if (value instanceof Number number) {
            return (int) Math.min(Integer.MAX_VALUE, number.longValue());
        }
        throw new IllegalArgumentException("'skip' and 'top' must be numbers.");
    }

    private static RuleEntity toRule(SubscriptionEntity subscription, String name, Map<?, ?> rawDescription) {
        Map<String, Object> description = normalizeKeys(rawDescription);
        String action = description.get("sql-rule-action") instanceof Map<?, ?> sqlAction
                ? optionalString(normalizeKeys(sqlAction), "expression")
                : null;
        if (description.get("sql-filter") instanceof Map<?, ?> sql) {
            String expression = requiredString(normalizeKeys(sql), "expression");
            return new RuleEntity(subscription.topicName(), subscription.name(), name, "SqlFilter", expression,
                    null, null, null, null, null, null, null, null, Map.of(), Map.of(), action, Instant.now());
        }
        if (description.get("correlation-filter") instanceof Map<?, ?> rawCorrelation) {
            Map<String, Object> correlation = normalizeKeys(rawCorrelation);
            Map<String, String> properties = new LinkedHashMap<>();
            Map<String, String> propertyTypes = new LinkedHashMap<>();
            if (correlation.get("properties") instanceof Map<?, ?> applicationProperties) {
                normalizeKeys(applicationProperties).forEach((key, value) -> {
                    properties.put(key, String.valueOf(value));
                    String type = propertyType(key, value);
                    if (type != null) {
                        propertyTypes.put(key, type);
                    }
                });
            }
            return new RuleEntity(subscription.topicName(), subscription.name(), name, "CorrelationFilter", null,
                    optionalString(correlation, "correlation-id"), optionalString(correlation, "message-id"),
                    optionalString(correlation, "to"), optionalString(correlation, "reply-to"),
                    optionalString(correlation, "label"), optionalString(correlation, "session-id"),
                    optionalString(correlation, "reply-to-session-id"), optionalString(correlation, "content-type"),
                    properties, propertyTypes, action, Instant.now());
        }
        throw new IllegalArgumentException("The rule description must hold a 'sql-filter' or a 'correlation-filter'.");
    }

    private static String optionalString(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value == null ? null : value.toString();
    }

    /**
     * The XML Schema type the rule store keeps for a correlation property value, as the Atom API
     * tags it; null for a string. A value of any other AMQP type is refused, since the broker
     * filter could never match it.
     */
    private static String propertyType(String key, Object value) {
        return switch (value) {
            case String ignored -> null;
            case Symbol ignored -> null;
            case Character ignored -> null;
            case Boolean ignored -> "boolean";
            case Integer ignored -> "int";
            case Long ignored -> "long";
            case Short ignored -> "short";
            case Byte ignored -> "byte";
            case Double ignored -> "double";
            case Float ignored -> "float";
            default -> throw new IllegalArgumentException("The correlation filter property '" + key
                    + "' has a type floci-az cannot filter on: " + value.getClass().getSimpleName());
        };
    }

    // ── Reply encoding ───────────────────────────────────────────────────────

    /** A rule as the SDKs decode it: {@code [filter, action, name, created-at]}. */
    static DescribedType describe(RuleEntity rule) {
        return described(RULE_DESCRIPTION, Arrays.asList(filter(rule), action(rule), rule.name(),
                rule.createdAt() == null ? null : Date.from(rule.createdAt())));
    }

    private static DescribedType filter(RuleEntity rule) {
        return switch (rule.filterType()) {
            case "SqlFilter" -> described(SQL_FILTER, List.of(rule.sqlExpression(), SQL_COMPATIBILITY_LEVEL));
            case "FalseFilter" -> described(FALSE_FILTER, List.of());
            case "CorrelationFilter" -> described(CORRELATION_FILTER, Arrays.asList(
                    rule.correlationId(), rule.messageId(), rule.to(), rule.replyTo(), rule.label(),
                    rule.sessionId(), rule.replyToSessionId(), rule.contentType(), typedProperties(rule)));
            default -> described(TRUE_FILTER, List.of());
        };
    }

    private static DescribedType action(RuleEntity rule) {
        return rule.actionSqlExpression() == null
                ? described(EMPTY_RULE_ACTION, List.of())
                : described(SQL_RULE_ACTION, List.of(rule.actionSqlExpression(), SQL_COMPATIBILITY_LEVEL));
    }

    /** The correlation properties with the type they were declared with, so the SDKs read back what was set. */
    private static Map<String, Object> typedProperties(RuleEntity rule) {
        Map<String, Object> properties = new LinkedHashMap<>();
        rule.correlationProperties().forEach((key, value) ->
                properties.put(key, typedValue(value, rule.correlationPropertyTypes().get(key))));
        return properties;
    }

    private static Object typedValue(String value, String type) {
        if (type == null) {
            return value;
        }
        try {
            return switch (type.toLowerCase(Locale.ROOT)) {
                case "boolean" -> Boolean.valueOf(value.trim());
                case "int" -> Integer.valueOf(value.trim());
                case "long" -> Long.valueOf(value.trim());
                case "short" -> Short.valueOf(value.trim());
                case "byte" -> Byte.valueOf(value.trim());
                case "double", "decimal" -> Double.valueOf(value.trim());
                case "float" -> Float.valueOf(value.trim());
                default -> value;
            };
        } catch (NumberFormatException e) {
            return value;
        }
    }

    private static DescribedType described(UnsignedLong descriptor, List<?> fields) {
        return new RuleDescribedType(descriptor, new ArrayList<>(fields));
    }

    private record RuleDescribedType(Object getDescriptor, Object getDescribed) implements DescribedType {
    }

    private static Message error(Message request, int status, String description, Symbol condition) {
        return AmqpManagementReply.toEntityRequest(request, status, description, condition);
    }
}
