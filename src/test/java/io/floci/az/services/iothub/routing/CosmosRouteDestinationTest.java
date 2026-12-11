package io.floci.az.services.iothub.routing;

import io.floci.az.services.cosmos.CosmosHandler;
import io.floci.az.services.iothub.mqtt.IotHubRef;
import io.floci.az.services.iothub.mqtt.IotHubTelemetry;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Messages routed to a Cosmos DB endpoint, written into floci-az's own Cosmos DB for NoSQL. */
@QuarkusTest
class CosmosRouteDestinationTest {

    private static final String ACCT = "routeacct";
    private static final String DB = "telemetry";
    private static final IotHubRef HUB = new IotHubRef("AzureCloud", "route-hub", 1);
    private static final Instant ENQUEUED = Instant.parse("2026-12-11T08:00:00Z");

    @Inject
    CosmosRouteDestination destination;

    @Inject
    CosmosHandler cosmos;

    @BeforeEach
    void setUp() {
        given().post("/_floci/state/reset").then().statusCode(200);
        cosmos.ensureDatabase(ACCT, DB);
        container("readings", "/deviceId");
        container("plain", "/id");
    }

    private void container(String id, String path) {
        cosmos.putContainer(ACCT, DB, Map.of("id", id, "partitionKey", Map.of("paths", List.of(path), "kind", "Hash")));
    }

    private static Map<String, Object> endpoint(String container, Map<String, Object> changes) {
        Map<String, Object> endpoint = new HashMap<>(Map.of("name", "store",
                "endpointUri", "https://" + ACCT + ".documents.azure.com:443/", "databaseName", DB,
                "containerName", container, "primaryKey", "****"));
        endpoint.putAll(changes);
        return endpoint;
    }

    private static IotHubTelemetry message(String id, String body, Map<String, String> system) {
        return new IotHubTelemetry(HUB, "d1", "638700000000000001", body.getBytes(StandardCharsets.UTF_8), system,
                Map.of("room", "lab"), ENQUEUED, id);
    }

    private static IotHubTelemetry json(String id, String body) {
        return message(id, body, Map.of("ct", "application/json", "ce", "utf-8"));
    }

    /** Delivers to a {@code cosmosDBSqlContainers} endpoint, or a collections one when it names no container. */
    private void deliver(Map<String, Object> endpoint, IotHubTelemetry telemetry) {
        String type = endpoint.containsKey("containerName") ? "cosmosDBSqlContainers" : "cosmosDBSqlCollections";
        destination.deliver(type, endpoint, telemetry, RoutingMessage.of(telemetry));
    }

    private static List<Map<String, Object>> documents(String container) {
        return given().get("/" + ACCT + "-cosmos/dbs/" + DB + "/colls/" + container + "/docs")
                .then().statusCode(200).extract().path("Documents");
    }

    @Test
    void aJsonMessageIsWrittenWithItsBodyAndProperties() {
        deliver(endpoint("plain", Map.of()), json("m1", "{\"temperature\": 31.5}"));

        List<Map<String, Object>> written = documents("plain");
        assertEquals(1, written.size());
        Map<String, Object> document = written.getFirst();
        assertEquals(CosmosRouteDestination.documentId("m1", "store"), document.get("id"));
        assertEquals(Map.of("temperature", 31.5f), document.get("body"));
        assertEquals(Map.of("room", "lab"), document.get("applicationProperties"));
        @SuppressWarnings("unchecked")
        Map<String, Object> system = (Map<String, Object>) document.get("systemProperties");
        assertEquals("application/json", system.get("contentType"));
        assertEquals("utf-8", system.get("contentEncoding"));
        assertEquals("d1", system.get("connectionDeviceId"));
        assertEquals("638700000000000001", system.get("connectionDeviceGenerationId"));
        assertEquals("2026-12-11T08:00:00Z", system.get("enqueuedTime"));
        assertTrue(String.valueOf(system.get("connectionAuthMethod")).contains("\"sas\""));
    }

    @ParameterizedTest
    @ValueSource(strings = {"text/plain|utf-8", "application/json|utf-16", "application/json|", "|"})
    void anyOtherMessageHasItsBodyInBase64(String properties) {
        String[] parts = properties.split("\\|", -1);
        Map<String, String> system = new HashMap<>();
        if (!parts[0].isEmpty()) {
            system.put("ct", parts[0]);
        }
        if (!parts[1].isEmpty()) {
            system.put("ce", parts[1]);
        }
        deliver(endpoint("plain", Map.of()), message("m1", "{\"t\": 1}", system));
        assertEquals(Base64.getEncoder().encodeToString("{\"t\": 1}".getBytes(StandardCharsets.UTF_8)),
                documents("plain").getFirst().get("body"));
    }

    @Test
    void aJsonMessageWithBytesThatAreNotUtf8KeepsThemInBase64() {
        byte[] body = {'{', '"', 't', '"', ':', '"', (byte) 0xC3, (byte) 0x28, '"', '}'};
        IotHubTelemetry malformed = new IotHubTelemetry(HUB, "d1", "638700000000000001", body,
                Map.of("ct", "application/json", "ce", "utf-8"), Map.of(), ENQUEUED, "m1");
        deliver(endpoint("plain", Map.of()), malformed);
        assertArrayEquals(body, Base64.getDecoder().decode((String) documents("plain").getFirst().get("body")),
                "the original bytes, not U+FFFD in their place");
    }

    @Test
    void aPartitionKeyNameWithATildeMatchesItsEscapedPath() {
        container("tilde", "/site~0id");
        deliver(endpoint("tilde", Map.of("partitionKeyName", "site~id", "partitionKeyTemplate", "{deviceid}")),
                json("m1", "{}"));
        deliver(endpoint("tilde", Map.of("partitionKeyName", "site~0id", "partitionKeyTemplate", "{deviceid}")),
                json("m2", "{}"));
        List<Map<String, Object>> written = documents("tilde");
        assertEquals(1, written.size(), "the escaped name is not the property the path selects");
        assertEquals("d1", written.getFirst().get("site~id"));
    }

    @Test
    void aDisabledCosmosDbTakesNothing() {
        CosmosHandler disabled = mock(CosmosHandler.class);
        when(disabled.getServiceType()).thenReturn("cosmos");
        when(disabled.enabled("cosmos")).thenReturn(false);
        new CosmosRouteDestination(disabled).deliver("cosmosDBSqlContainers", endpoint("plain", Map.of()),
                json("m1", "{}"), RoutingMessage.of(json("m1", "{}")));
        verify(disabled, never()).upsertDocument(any(), any(), any(), any());
    }

    @Test
    void aJsonMessageWhoseBodyIsNotJsonHasItsBodyInBase64() {
        deliver(endpoint("plain", Map.of()), json("m1", "{\"t\": 1} trailing"));
        deliver(endpoint("plain", Map.of()), json("m2", ""));
        assertEquals(Set.of(Base64.getEncoder().encodeToString("{\"t\": 1} trailing".getBytes(
                StandardCharsets.UTF_8)), ""), documents("plain").stream().map(d -> d.get("body")).collect(
                Collectors.toSet()));
    }

    @Test
    void aMessageOfferedAgainReplacesItsDocument() {
        deliver(endpoint("plain", Map.of()), json("m1", "{\"t\": 1}"));
        deliver(endpoint("plain", Map.of()), json("m1", "{\"t\": 1}"));
        deliver(endpoint("plain", Map.of()), json("m2", "{\"t\": 2}"));
        assertEquals(Set.of(CosmosRouteDestination.documentId("m1", "store"),
                CosmosRouteDestination.documentId("m2", "store")),
                documents("plain").stream().map(d -> d.get("id")).collect(Collectors.toSet()));
    }

    @Test
    void twoEndpointsThatNameOneContainerEachWriteTheirOwnDocument() {
        deliver(endpoint("plain", Map.of()), json("m1", "{}"));
        deliver(endpoint("plain", Map.of("name", "Archive")), json("m1", "{}"));
        deliver(endpoint("plain", Map.of("name", "ARCHIVE")), json("m1", "{}"));
        assertEquals(2, documents("plain").size(), "endpoint names are compared ignoring case");
    }

    @Test
    void theSyntheticPartitionKeyIsTheExpandedTemplate() {
        deliver(endpoint("readings", Map.of("partitionKeyName", "deviceId",
                "partitionKeyTemplate", "{iothub}-{deviceid}-{YYYY}{MM}{DD}")), json("m1", "{}"));
        Map<String, Object> document = documents("readings").getFirst();
        assertEquals("route-hub-d1-20261211", document.get("deviceId"));
        given().header("x-ms-documentdb-partitionkey", "[\"route-hub-d1-20261211\"]")
                .get("/" + ACCT + "-cosmos/dbs/" + DB + "/colls/readings/docs/" + document.get("id"))
                .then().statusCode(200);
    }

    @Test
    void aCollectionsEndpointWritesToItsCollection() {
        Map<String, Object> collections = endpoint("unused", Map.of("collectionName", "readings",
                "partitionKeyName", "deviceId", "partitionKeyTemplate", "{deviceid}",
                "endpointUri", "http://localhost:4577/" + ACCT + "-cosmos/"));
        collections.remove("containerName");
        deliver(collections, json("m1", "{}"));
        assertEquals("d1", documents("readings").getFirst().get("deviceId"));
    }

    @Test
    void theEndpointsTypeNamesTheFieldItsContainerIsTakenFrom() {
        Map<String, Object> both = endpoint("plain", Map.of("collectionName", "readings",
                "partitionKeyName", "deviceId", "partitionKeyTemplate", "{deviceid}"));
        destination.deliver("cosmosDBSqlCollections", both, json("m1", "{}"), RoutingMessage.of(json("m1", "{}")));
        assertEquals(1, documents("readings").size(), "a collections endpoint writes to its collectionName");
        assertEquals(0, documents("plain").size(), "not to a containerName it also carries");
    }

    @Test
    void anUndeliverableMessageIsDroppedWithoutThrowing() {
        deliver(endpoint("missing", Map.of()), json("m1", "{}"));
        deliver(endpoint("plain", Map.of("endpointUri", "https://other.documents.azure.com/")),
                json("m2", "{}"));
        deliver(endpoint("plain", Map.of("databaseName", "nodb")), json("m3", "{}"));
        deliver(endpoint("readings", Map.of("partitionKeyName", "site",
                "partitionKeyTemplate", "{deviceid}")), json("m4", "{}"));
        deliver(endpoint("plain", Map.of("partitionKeyName", "id",
                "partitionKeyTemplate", "{deviceid}")), json("m5", "{}"));
        String large = "\"" + "x".repeat(2 * 1024 * 1024) + "\"";
        deliver(endpoint("plain", Map.of()), json("m6", large));

        assertEquals(List.of(), documents("plain"));
        assertEquals(List.of(), documents("readings"));
    }

    @Test
    void aWriteWithoutAPartitionKeyNameLeavesTheDocumentAsItIs() {
        deliver(endpoint("readings", Map.of()), json("m1", "{}"));
        Map<String, Object> document = documents("readings").getFirst();
        assertTrue(!document.containsKey("deviceId"), "the container's path is not filled in");
    }
}
