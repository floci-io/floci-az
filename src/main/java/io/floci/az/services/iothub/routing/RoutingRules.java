package io.floci.az.services.iothub.routing;

import io.floci.az.services.iothub.IotHubModels;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The checks a hub's {@code properties.routing} must pass before it is stored, from the {@code Microsoft.Devices}
 * resource-manager spec (2023-06-30). The checks do not depend on the request's {@code api-version}: they also accept
 * what 2022-04-30-preview, the version azurerm pins, sends (see {@link #COSMOS_ENDPOINT_TYPES} and {@link #SOURCES}).
 * <ul>
 *   <li>Endpoint and route names match {@code ^[A-Za-z0-9-._]{1,64}$}. "The following names are reserved: events,
 *       fileNotifications, $default. Endpoint names must be unique across endpoint types." A route name "must be
 *       unique". Names are compared ignoring case, as IoT Hub messaging is not case-sensitive.</li>
 *   <li>"A maximum of 10 custom endpoints are allowed across all endpoint types for paid hubs and only 1 custom
 *       endpoint is allowed across all endpoint types for free hubs." "A maximum of 100 routing rules are allowed for
 *       paid hubs and a maximum of 5 routing rules are allowed for free hubs."</li>
 *   <li>A route needs {@code name}, {@code source}, {@code endpointNames} (one endpoint: "Currently only one endpoint
 *       is allowed") and {@code isEnabled}; the fallback route the same but {@code name}, with {@code DeviceMessages}
 *       its only source. A Cosmos DB endpoint needs {@code endpointUri}, {@code databaseName} and
 *       {@code containerName} in {@code cosmosDBSqlContainers}, or {@code collectionName} in
 *       {@code cosmosDBSqlCollections}; a storage endpoint {@code containerName}.</li>
 *   <li>An endpoint reaches its target one way: {@code authenticationType} is {@code keyBased} (the default) or
 *       {@code identityBased}. Key-based needs the {@code connectionString}, or a Cosmos DB key; identity-based needs
 *       the {@code endpointUri}, and for Service Bus and Event Hubs the {@code entityPath}. An {@code endpointUri}
 *       "must include the protocol": {@code sb://} for Service Bus and Event Hubs, {@code https://} for storage and
 *       Cosmos DB. Whether the target exists, or the credentials open it, is not checked. A Cosmos DB endpoint may
 *       also name floci-az's own data-plane URL, {@code http(s)://{host}/{account}-cosmos/}, the
 *       {@code documentEndpoint} its Cosmos DB accounts answer ({@link CosmosEndpoints}).</li>
 *   <li>A Cosmos DB endpoint's {@code partitionKeyTemplate} "must include at least one of the following placeholders:
 *       {iothub}, {deviceid}, {DD}, {MM}, and {YYYY}. Any one placeholder may be specified at most once", and is
 *       "required if PartitionKeyName is specified". Placeholders are matched as the spec writes them.</li>
 *   <li>A condition must parse: "The query syntax must be correct for the route to be saved" (Learn).</li>
 *   <li>An enabled route must name an endpoint the hub has: a custom one, or the built-in {@code events}.</li>
 * </ul>
 * Enrichments are stored as sent and not checked.
 */
public final class RoutingRules {

    /** The only routing source the router delivers, and the fallback route's. */
    public static final String DEVICE_MESSAGES = "DeviceMessages";

    /** The custom endpoint lists a hub has, empty, before any routing is configured. */
    public static final List<String> DEFAULT_ENDPOINT_TYPES = List.of("serviceBusQueues", "serviceBusTopics",
            "eventHubs", "storageContainers", "cosmosDBSqlContainers");

    /** The custom endpoint lists of {@code RoutingEndpoints}. */
    public static final List<String> ENDPOINT_TYPES = Stream.concat(DEFAULT_ENDPOINT_TYPES.stream(),
            Stream.of("cosmosDBSqlCollections")).toList();

    /**
     * The Cosmos DB endpoint lists: {@code cosmosDBSqlContainers} with {@code containerName} (2023-06-30-preview and
     * later), and {@code cosmosDBSqlCollections} with {@code collectionName} (2022-04-30-preview and
     * 2022-11-15-preview, which azurerm sends). Either is accepted at any {@code api-version} and stored as sent.
     */
    public static final List<String> COSMOS_ENDPOINT_TYPES = List.of("cosmosDBSqlContainers", "cosmosDBSqlCollections");

    /**
     * {@code RoutingSource} without its {@code Invalid} sentinel, which names no source a route could read: 2023-06-30's
     * values plus {@code DigitalTwinChangeEvents} and {@code MqttBrokerMessages}, which the preview versions (azurerm's
     * 2022-04-30-preview among them) add. Accepted at any {@code api-version}.
     */
    public static final List<String> SOURCES = List.of(DEVICE_MESSAGES, "TwinChangeEvents",
            "DeviceLifecycleEvents", "DeviceJobLifecycleEvents", "DigitalTwinChangeEvents",
            "DeviceConnectionStateEvents", "MqttBrokerMessages");

    private static final Pattern NAME = Pattern.compile("^[A-Za-z0-9-._]{1,64}$");
    private static final Set<String> RESERVED = Set.of(IotHubModels.EVENTS_ENDPOINT, "filenotifications", "$default");
    private static final Map<String, List<String>> REQUIRED_FIELDS = Map.of(
            "cosmosDBSqlContainers", List.of("endpointUri", "databaseName", "containerName"),
            "cosmosDBSqlCollections", List.of("endpointUri", "databaseName", "collectionName"),
            "storageContainers", List.of("containerName"));
    /** The protocol each endpoint type's {@code endpointUri} "must include" (2023-06-30). */
    private static final Map<String, String> URI_SCHEMES = Map.of("serviceBusQueues", "sb", "serviceBusTopics", "sb",
            "eventHubs", "sb", "storageContainers", "https", "cosmosDBSqlContainers", "https",
            "cosmosDBSqlCollections", "https");
    /** The endpoint fields the spec types as strings: a value of another type is refused, not skipped. */
    private static final List<String> STRING_FIELDS = List.of("connectionString", "endpointUri", "entityPath",
            "authenticationType", "subscriptionId", "resourceGroup", "containerName", "collectionName", "databaseName",
            "primaryKey", "secondaryKey", "partitionKeyName", "partitionKeyTemplate", "fileNameFormat", "encoding");
    private static final Set<String> ENTITY_PATH_TYPES = Set.of("serviceBusQueues", "serviceBusTopics", "eventHubs");
    private static final int MAX_ENDPOINTS = 10;
    private static final int MAX_FREE_ENDPOINTS = 1;
    private static final int MAX_ROUTES = 100;
    private static final int MAX_FREE_ROUTES = 5;

    private RoutingRules() {
    }

    /** What is wrong with {@code routing}, the {@code properties.routing} a request sends; empty when nothing is. */
    public static Optional<String> problem(Object routing, boolean freeTier) {
        if (routing == null) {
            return Optional.empty();
        }
        if (!(routing instanceof Map<?, ?> sections)) {
            return Optional.of("The 'routing' of an IoT hub must be an object.");
        }
        Set<String> endpoints = new HashSet<>();
        Optional<String> problem = endpointProblem(sections.get("endpoints"), endpoints, freeTier);
        if (problem.isPresent()) {
            return problem;
        }
        problem = routesProblem(sections.get("routes"), endpoints, freeTier);
        if (problem.isPresent()) {
            return problem;
        }
        return fallbackProblem(sections.get("fallbackRoute"), endpoints);
    }

    private static Optional<String> endpointProblem(Object sent, Set<String> names, boolean freeTier) {
        if (sent == null) {
            return Optional.empty();
        }
        if (!(sent instanceof Map<?, ?> lists)) {
            return Optional.of("The 'routing.endpoints' of an IoT hub must be an object.");
        }
        int count = 0;
        for (String type : ENDPOINT_TYPES) {
            Object list = lists.get(type);
            if (list == null) {
                continue;
            }
            if (!(list instanceof List<?> entries)) {
                return Optional.of("The 'routing.endpoints." + type + "' of an IoT hub must be a list.");
            }
            for (Object entry : entries) {
                if (!(entry instanceof Map<?, ?> endpoint)) {
                    return Optional.of("Every entry of 'routing.endpoints." + type + "' must be an object.");
                }
                Optional<String> problem = endpointProblem(type, endpoint, names);
                if (problem.isPresent()) {
                    return problem;
                }
                count++;
            }
        }
        int max = freeTier ? MAX_FREE_ENDPOINTS : MAX_ENDPOINTS;
        if (count > max) {
            return Optional.of("An IoT hub on " + (freeTier ? "the free tier" : "a paid tier") + " can have at most "
                    + max + " custom endpoint" + (max == 1 ? "" : "s") + " across all endpoint types; the request"
                    + " sends " + count + ".");
        }
        return Optional.empty();
    }

    private static Optional<String> endpointProblem(String type, Map<?, ?> endpoint, Set<String> names) {
        if (!(endpoint.get("name") instanceof String name) || !NAME.matcher(name).matches()) {
            return Optional.of("The endpoint name '" + endpoint.get("name") + "' in 'routing.endpoints." + type
                    + "' is invalid: it can only include alphanumeric characters, periods, underscores and hyphens,"
                    + " up to 64 characters.");
        }
        String key = name.toLowerCase(Locale.ROOT);
        if (RESERVED.contains(key)) {
            return Optional.of("The endpoint name '" + name + "' is reserved: events, fileNotifications and $default"
                    + " cannot name a custom endpoint.");
        }
        if (!names.add(key)) {
            return Optional.of("The endpoint name '" + name + "' is used twice: endpoint names must be unique across"
                    + " endpoint types.");
        }
        for (String field : STRING_FIELDS) {
            Object value = endpoint.get(field);
            if (value != null && !(value instanceof String)) {
                return Optional.of("The '" + field + "' of the endpoint '" + name + "' in 'routing.endpoints." + type
                        + "' must be a string.");
            }
        }
        for (String field : REQUIRED_FIELDS.getOrDefault(type, List.of())) {
            if (!present(endpoint, field)) {
                return missing(type, name, field);
            }
        }
        return targetProblem(type, name, endpoint);
    }

    /** What keeps {@code endpoint} from naming its target and how to authenticate to it; empty when nothing does. */
    private static Optional<String> targetProblem(String type, String name, Map<?, ?> endpoint) {
        Object authentication = endpoint.get("authenticationType");
        boolean identityBased = authentication instanceof String text && "identityBased".equalsIgnoreCase(text);
        boolean keyBased = authentication == null
                || authentication instanceof String text && "keyBased".equalsIgnoreCase(text);
        if (!identityBased && !keyBased) {
            return Optional.of("The 'authenticationType' of the endpoint '" + name + "' is '" + authentication
                    + "': it must be keyBased or identityBased.");
        }
        if (present(endpoint, "endpointUri")) {
            String scheme = URI_SCHEMES.get(type);
            String uri = (String) endpoint.get("endpointUri");
            boolean flociCosmos = COSMOS_ENDPOINT_TYPES.contains(type) && CosmosEndpoints.isFlociForm(uri);
            if (!flociCosmos && !hasScheme(uri, scheme)) {
                return Optional.of("The 'endpointUri' of the endpoint '" + name + "' in 'routing.endpoints." + type
                        + "' must be a URL that includes the protocol " + scheme + "://.");
            }
        }
        if (COSMOS_ENDPOINT_TYPES.contains(type)) {
            Optional<String> problem = partitionKeyProblem(type, name, endpoint);
            if (problem.isPresent()) {
                return problem;
            }
        }
        if (identityBased) {
            if (!present(endpoint, "endpointUri")) {
                return missing(type, name, "endpointUri");
            }
            if (ENTITY_PATH_TYPES.contains(type) && !present(endpoint, "entityPath")) {
                return missing(type, name, "entityPath");
            }
        } else if (COSMOS_ENDPOINT_TYPES.contains(type)) {
            if (!present(endpoint, "primaryKey") && !present(endpoint, "secondaryKey")) {
                return Optional.of("The endpoint '" + name + "' in 'routing.endpoints." + type + "' is key-based, so it"
                        + " needs a 'primaryKey' or 'secondaryKey'; or set 'authenticationType' to identityBased.");
            }
        } else if (!present(endpoint, "connectionString")) {
            return Optional.of("The endpoint '" + name + "' in 'routing.endpoints." + type + "' is key-based, so it"
                    + " needs a 'connectionString'; or set 'authenticationType' to identityBased with an"
                    + " 'endpointUri'.");
        }
        return Optional.empty();
    }

    /** What is wrong with a Cosmos DB endpoint's synthetic partition key; empty when nothing is. */
    private static Optional<String> partitionKeyProblem(String type, String name, Map<?, ?> endpoint) {
        boolean named = present(endpoint, "partitionKeyName");
        if (!present(endpoint, "partitionKeyTemplate")) {
            return named ? missing(type, name, "partitionKeyTemplate") : Optional.empty();
        }
        String template = (String) endpoint.get("partitionKeyTemplate");
        int placeholders = 0;
        for (String placeholder : PartitionKeyTemplate.PLACEHOLDERS) {
            int first = template.indexOf(placeholder);
            if (first < 0) {
                continue;
            }
            if (template.indexOf(placeholder, first + 1) >= 0) {
                return Optional.of("The 'partitionKeyTemplate' of the endpoint '" + name + "' uses " + placeholder
                        + " twice: each placeholder may be used at most once.");
            }
            placeholders++;
        }
        if (placeholders == 0) {
            return Optional.of("The 'partitionKeyTemplate' of the endpoint '" + name + "' must include at least one"
                    + " of the placeholders " + String.join(", ", PartitionKeyTemplate.PLACEHOLDERS) + ".");
        }
        return Optional.empty();
    }

    private static boolean present(Map<?, ?> endpoint, String field) {
        return endpoint.get(field) instanceof String value && !value.isBlank();
    }

    private static boolean hasScheme(String uri, String scheme) {
        try {
            URI parsed = new URI(uri.trim());
            return scheme.equalsIgnoreCase(parsed.getScheme()) && parsed.getHost() != null;
        } catch (URISyntaxException e) {
            return false;
        }
    }

    private static Optional<String> missing(String type, String name, String field) {
        return Optional.of("The endpoint '" + name + "' in 'routing.endpoints." + type + "' needs a '" + field + "'.");
    }

    private static Optional<String> routesProblem(Object sent, Set<String> endpoints, boolean freeTier) {
        if (sent == null) {
            return Optional.empty();
        }
        if (!(sent instanceof List<?> routes)) {
            return Optional.of("The 'routing.routes' of an IoT hub must be a list.");
        }
        int max = freeTier ? MAX_FREE_ROUTES : MAX_ROUTES;
        if (routes.size() > max) {
            return Optional.of("An IoT hub on " + (freeTier ? "the free tier" : "a paid tier") + " can have at most "
                    + max + " routes; the request sends " + routes.size() + ".");
        }
        Set<String> names = new HashSet<>();
        for (Object entry : routes) {
            if (!(entry instanceof Map<?, ?> route)) {
                return Optional.of("Every entry of 'routing.routes' must be an object.");
            }
            if (!(route.get("name") instanceof String name) || !NAME.matcher(name).matches()) {
                return Optional.of("The route name '" + route.get("name") + "' is invalid: it can only include"
                        + " alphanumeric characters, periods, underscores and hyphens, up to 64 characters.");
            }
            if (!names.add(name.toLowerCase(Locale.ROOT))) {
                return Optional.of("The route name '" + name + "' is used twice: route names must be unique.");
            }
            Optional<String> problem = routeProblem("route '" + name + "'", route, SOURCES, endpoints);
            if (problem.isPresent()) {
                return problem;
            }
        }
        return Optional.empty();
    }

    private static Optional<String> fallbackProblem(Object sent, Set<String> endpoints) {
        if (sent == null) {
            return Optional.empty();
        }
        if (!(sent instanceof Map<?, ?> route)) {
            return Optional.of("The 'routing.fallbackRoute' of an IoT hub must be an object.");
        }
        return routeProblem("fallback route", route, List.of(DEVICE_MESSAGES), endpoints);
    }

    private static Optional<String> routeProblem(String what, Map<?, ?> route, List<String> sources,
                                                 Set<String> endpoints) {
        Object source = route.get("source");
        if (!(source instanceof String text) || sources.stream().noneMatch(text::equalsIgnoreCase)) {
            return Optional.of("The source '" + source + "' of the " + what + " is invalid: it must be one of "
                    + String.join(", ", sources) + ".");
        }
        if (!(route.get("isEnabled") instanceof Boolean enabled)) {
            return Optional.of("The " + what + " needs 'isEnabled', true or false.");
        }
        if (!(route.get("endpointNames") instanceof List<?> names) || names.size() != 1
                || !(names.getFirst() instanceof String endpoint)) {
            return Optional.of("The " + what + " must name exactly one endpoint in 'endpointNames'.");
        }
        Object condition = route.get("condition");
        if (condition != null && !(condition instanceof String)) {
            return Optional.of("The condition of the " + what + " must be a string.");
        }
        try {
            RouteCondition.parse((String) condition);
        } catch (RouteCondition.InvalidCondition e) {
            return Optional.of("The " + what + " cannot be saved. " + e.getMessage());
        }
        if (enabled && !IotHubModels.EVENTS_ENDPOINT.equalsIgnoreCase(endpoint)
                && !endpoints.contains(endpoint.toLowerCase(Locale.ROOT))) {
            return Optional.of("The " + what + " names the endpoint '" + endpoint + "', which the hub does not have:"
                    + " name a custom endpoint in 'routing.endpoints' or the built-in '" + IotHubModels.EVENTS_ENDPOINT + "'.");
        }
        return Optional.empty();
    }
}
