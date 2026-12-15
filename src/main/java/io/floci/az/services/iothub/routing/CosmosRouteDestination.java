package io.floci.az.services.iothub.routing;

import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudSuffix;
import io.floci.az.services.cosmos.CosmosHandler;
import io.floci.az.services.iothub.mqtt.IotHubTelemetry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Writes messages routed to a Cosmos DB endpoint ({@code cosmosDBSqlContainers} or {@code cosmosDBSqlCollections})
 * into floci-az's own Cosmos DB for NoSQL, in-process. Nothing is sent over the network: the endpoint's
 * {@code endpointUri} names a local account ({@link CosmosEndpoints}), and its keys or identity are not checked, as
 * floci-az's Cosmos DB checks neither.
 *
 * <p>Each message is one document per endpoint, upserted under an id derived from the message's
 * {@link IotHubTelemetry#id()} and the endpoint's name ({@link #documentId}): a message offered again replaces its
 * document rather than adding one, and two endpoints that name one container each write their own. Learn gives no
 * document shape, so this one is floci-az's: the three parts Learn's message format page names, {@code body}, {@code systemProperties} and
 * {@code applicationProperties}, plus {@code id} and, with {@code partitionKeyName}, the synthetic partition key.
 * The body is its JSON value when the message's content type is {@code application/json} and its content encoding
 * {@code UTF-8} (both ignoring case), as Learn's endpoints page says, and otherwise, or when it does not parse, a
 * base64 string.
 *
 * <p>A message that can never be written, because the endpoint names no local account, the database or container
 * does not exist, the partition key does not fit the container, or Cosmos DB refuses the document, is dropped for
 * that endpoint, logged at WARN once per endpoint and cause, never with the payload or keys. Anything else is thrown,
 * so the message is offered again.
 */
@ApplicationScoped
public class CosmosRouteDestination implements IotHubRouteDestination {

    private static final Logger LOG = Logger.getLogger(CosmosRouteDestination.class);

    private static final String JSON_CONTENT_TYPE = "application/json";
    private static final String UTF_8 = "utf-8";
    /** The document's own fields, which a synthetic partition key may not replace. */
    private static final Set<String> DOCUMENT_FIELDS = Set.of("id", "body", "systemProperties",
            "applicationProperties");

    private final CosmosHandler cosmos;
    /** The cause last logged at WARN for each endpoint that is failing, by hub and endpoint name (lower case). */
    private final Map<String, String> failing = new ConcurrentHashMap<>();

    @Inject
    public CosmosRouteDestination(CosmosHandler cosmos) {
        this.cosmos = cosmos;
    }

    @Override
    public List<String> endpointTypes() {
        return RoutingRules.COSMOS_ENDPOINT_TYPES;
    }

    @Override
    public void deliver(String endpointType, Map<String, Object> endpoint, IotHubTelemetry telemetry,
                        RoutingMessage message) {
        String name = endpoint.get("name") instanceof String text ? text : "";
        String key = hubKey(telemetry.hub().name()) + name.toLowerCase(Locale.ROOT);
        try {
            write(endpointType, endpoint, name, telemetry, message);
        } catch (Undeliverable e) {
            if (!e.getMessage().equals(failing.put(key, e.getMessage()))) {
                LOG.warnv("IoT hub {0}: dropped messages routed to the Cosmos DB endpoint {1}: {2}",
                        telemetry.hub().name(), name, e.getMessage());
            } else {
                LOG.debugv("IoT hub {0}: dropped a message from device {1} for the Cosmos DB endpoint {2}: {3}",
                        telemetry.hub().name(), telemetry.deviceId(), name, e.getMessage());
            }
            return;
        }
        if (failing.remove(key) != null) {
            LOG.infov("IoT hub {0}: the Cosmos DB endpoint {1} takes messages again", telemetry.hub().name(), name);
        }
    }

    @Override
    public void forget(String hubName) {
        String prefix = hubKey(hubName);
        failing.keySet().removeIf(key -> key.startsWith(prefix));
    }

    @Override
    public void forgetAll() {
        failing.clear();
    }

    private static String hubKey(String hubName) {
        return hubName.toLowerCase(Locale.ROOT) + "/";
    }

    private void write(String endpointType, Map<String, Object> endpoint, String name, IotHubTelemetry telemetry,
                       RoutingMessage message) throws Undeliverable {
        if (!cosmos.enabled(cosmos.getServiceType())) {
            throw new Undeliverable("Cosmos DB is disabled in floci-az");
        }
        String uri = endpoint.get("endpointUri") instanceof String text ? text : null;
        Optional<String> suffix = CloudCatalog.forName(telemetry.hub().cloud())
                .flatMap(cloud -> cloud.suffix(CloudSuffix.COSMOS));
        String account = CosmosEndpoints.account(uri, suffix).orElseThrow(() -> new Undeliverable(
                "its endpointUri names no Cosmos DB account of floci-az"));
        String database = text(endpoint, "databaseName");
        String container = text(endpoint, containerField(endpointType));
        if (database == null || container == null) {
            throw new Undeliverable("it names no database or container");
        }
        Map<String, Object> document = document(telemetry, message, name);
        String partitionKeyName = text(endpoint, "partitionKeyName");
        if (partitionKeyName != null) {
            checkPartitionKey(account, database, container, partitionKeyName);
            String template = text(endpoint, "partitionKeyTemplate");
            if (template == null) {
                throw new Undeliverable("it has a partitionKeyName but no partitionKeyTemplate");
            }
            document.put(partitionKeyName, PartitionKeyTemplate.expand(template, telemetry.hub().name(),
                    telemetry.deviceId(), telemetry.enqueuedTime()));
        }
        try {
            cosmos.upsertDocument(account, database, container, document);
        } catch (CosmosHandler.Refusal refusal) {
            // The status and code only: a refusal's message may quote the document.
            throw new Undeliverable(refusal.status() == 404
                    ? "the database '" + database + "' or container '" + container + "' does not exist in account '"
                            + account + "'"
                    : "Cosmos DB refused the document (" + refusal.status() + " " + refusal.code() + ")");
        }
    }

    /**
     * Refuses a {@code partitionKeyName} the container's partition key is not: the synthetic key is written to that
     * top-level property, so the container must be partitioned on {@code /{partitionKeyName}} alone, or the document
     * would land outside the partition the template chose.
     */
    private void checkPartitionKey(String account, String database, String container, String name)
            throws Undeliverable {
        if (name.contains("/") || name.startsWith("_") || DOCUMENT_FIELDS.contains(name)) {
            throw new Undeliverable("its partitionKeyName '" + name + "' cannot name a property of the document");
        }
        Optional<Map<String, Object>> definition = cosmos.container(account, database, container);
        if (definition.isEmpty()) {
            throw new Undeliverable("the database '" + database + "' or container '" + container
                    + "' does not exist in account '" + account + "'");
        }
        Object paths = definition.get().get("partitionKey") instanceof Map<?, ?> key ? key.get("paths") : null;
        // The container's path is a JSON Pointer: a '~' in the property name is written '~0' there ('/' is refused).
        if (!List.of("/" + name.replace("~", "~0")).equals(paths)) {
            throw new Undeliverable("its partitionKeyName '" + name + "' is not the partition key of container '"
                    + container + "' (" + paths + ")");
        }
    }

    /**
     * The field that names an endpoint's container, by its type: the field the PUT required of it, so a
     * {@code cosmosDBSqlCollections} endpoint that also carries a {@code containerName} still writes to its
     * {@code collectionName}.
     */
    static String containerField(String endpointType) {
        return "cosmosDBSqlCollections".equals(endpointType) ? "collectionName" : "containerName";
    }

    /**
     * The document a message is written as for the endpoint {@code endpointName}, without its partition key. The
     * system properties and the parsed body are {@code message}'s, shared by every endpoint the message goes to;
     * Cosmos DB copies the document as it writes it.
     */
    static Map<String, Object> document(IotHubTelemetry telemetry, RoutingMessage message, String endpointName) {
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("id", documentId(telemetry.id(), endpointName));
        document.put("body", body(telemetry, message));
        document.put("systemProperties", message.systemProperties());
        document.put("applicationProperties", telemetry.applicationProperties());
        return document;
    }

    /**
     * The id of the document the message {@code messageId} is written as for the endpoint {@code endpointName}: a
     * name-based UUID of the two, so it is the same each time the message is offered again, and differs between
     * endpoints. Endpoint names are compared ignoring case, as the router matches them.
     */
    static String documentId(String messageId, String endpointName) {
        return UUID.nameUUIDFromBytes((messageId + "\n" + endpointName.toLowerCase(Locale.ROOT))
                .getBytes(StandardCharsets.UTF_8)).toString();
    }

    /**
     * The body as the routes' queries read it ({@link RoutingMessage#body()}) when it is JSON in UTF-8, and otherwise,
     * or when it is not one JSON document, a base64 string, as a message whose content type says nothing is written.
     */
    private static Object body(IotHubTelemetry telemetry, RoutingMessage message) {
        if (isJson(telemetry.contentType()) && telemetry.contentEncoding() != null
                && UTF_8.equalsIgnoreCase(telemetry.contentEncoding().trim())) {
            Optional<JsonNode> parsed = message.body();
            if (parsed.isPresent()) {
                return parsed.get();
            }
        }
        return Base64.getEncoder().encodeToString(telemetry.body());
    }

    private static boolean isJson(String contentType) {
        if (contentType == null) {
            return false;
        }
        int parameters = contentType.indexOf(';');
        return JSON_CONTENT_TYPE.equalsIgnoreCase(
                (parameters < 0 ? contentType : contentType.substring(0, parameters)).trim());
    }

    private static String text(Map<String, Object> endpoint, String field) {
        return endpoint.get(field) instanceof String value && !value.isBlank() ? value : null;
    }

    /** Why messages to an endpoint can never be written; worded to follow "dropped messages ...: ". */
    private static final class Undeliverable extends Exception {
        Undeliverable(String reason) {
            super(reason, null, false, false);
        }
    }
}
