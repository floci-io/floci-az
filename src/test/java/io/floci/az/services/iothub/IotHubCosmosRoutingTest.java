package io.floci.az.services.iothub;

import io.floci.az.services.iothub.mqtt.IotHubRef;
import io.floci.az.services.iothub.routing.IotHubRouter.StoredRouting;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.floci.az.services.iothub.IotHubTestClient.*;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.oneOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Telemetry routed to a Cosmos DB endpoint, end to end: a hub's route, a device's HTTPS message, and the document the
 * Cosmos DB data plane serves. The MQTT path is covered by {@code IotHubMqttDockerTest}.
 */
@QuarkusTest
@DisplayName("IoT Hub message routing: Cosmos DB endpoints")
class IotHubCosmosRoutingTest {

    private static final String HUB = "cosmos-route-hub";
    private static final String ACCT = "hubroutes";
    private static final String DOCS = "/" + ACCT + "-cosmos/dbs/telemetry/colls/readings/docs";

    @Inject
    IotHubArmService arm;

    @BeforeEach
    void setUp() {
        given().post("/_floci/state/reset").then().statusCode(200);
        given().contentType("application/json").body("{\"id\": \"telemetry\"}")
                .post("/" + ACCT + "-cosmos/dbs").then().statusCode(201);
        given().contentType("application/json")
                .body("{\"id\": \"readings\", \"partitionKey\": {\"paths\": [\"/deviceId\"], \"kind\": \"Hash\"}}")
                .post("/" + ACCT + "-cosmos/dbs/telemetry/colls").then().statusCode(201);
        putHub(true);
    }

    /** The hub, with a route of hot readings to the Cosmos DB endpoint, enabled or not. */
    private static void putHub(boolean routeEnabled) {
        given().contentType("application/json").body("""
                {"location": "westus2", "sku": {"name": "S1", "capacity": 1},
                 "properties": {"routing": {
                   "endpoints": {"cosmosDBSqlContainers": [
                     {"name": "store", "endpointUri": "http://localhost:4577/%s-cosmos/", "databaseName": "telemetry",
                      "containerName": "readings", "primaryKey": "a2V5", "partitionKeyName": "deviceId",
                      "partitionKeyTemplate": "{deviceid}"}]},
                   "routes": [{"name": "hot", "source": "DeviceMessages", "condition": "$body.temperature > 30",
                               "endpointNames": ["store"], "isEnabled": %s}],
                   "fallbackRoute": {"name": "$fallback", "source": "DeviceMessages", "condition": "true",
                                     "endpointNames": ["events"], "isEnabled": true}}}}""".formatted(ACCT,
                        routeEnabled))
                .when().put(hubPath(HUB) + API).then().statusCode(oneOf(200, 201));
    }

    private static void send(String deviceId, String body) {
        owner(HUB).body("{\"deviceId\": \"" + deviceId + "\"}").when().put("/devices/" + deviceId + SERVICE_API);
        String key = owner(HUB).when().get("/devices/" + deviceId + SERVICE_API).then().statusCode(200)
                .extract().path("authentication.symmetricKey.primaryKey");
        given().header("Host", host(HUB)).urlEncodingEnabled(false)
                .header("Authorization", token(host(HUB) + "/devices/" + deviceId, null, key))
                .header("iothub-contenttype", "application/json").header("iothub-contentencoding", "utf-8")
                .header("iothub-app-site", "lab")
                .contentType("application/json").body(body)
                .when().post("/devices/" + deviceId + "/messages/events?api-version=2020-03-13")
                .then().statusCode(204);
    }

    private static List<Map<String, Object>> documents() {
        return given().get(DOCS).then().statusCode(200).extract().path("Documents");
    }

    @Test
    void aMessageTheRouteMatchesBecomesADocument() {
        send("sensor-1", "{\"temperature\": 35}");
        send("sensor-1", "{\"temperature\": 20}");

        List<Map<String, Object>> written = documents();
        assertEquals(1, written.size(), "the cool reading goes to the fallback route's events endpoint");
        Map<String, Object> document = written.getFirst();
        assertEquals("sensor-1", document.get("deviceId"));
        assertEquals(Map.of("temperature", 35), document.get("body"));
        assertEquals(Map.of("site", "lab"), document.get("applicationProperties"));
        given().header("x-ms-documentdb-partitionkey", "[\"sensor-1\"]").get(DOCS + "/" + document.get("id"))
                .then().statusCode(200);
    }

    @Test
    void theRouterReadsTheHubAgainAfterEveryWrite() {
        IotHubRef hub = arm.findByHost(host(HUB)).orElseThrow();
        StoredRouting read = arm.routing(hub).orElseThrow();
        // The hub is cached, so a read before the next write hands back the routing it decoded.
        assertSame(read.routing(), arm.routing(hub).orElseThrow().routing(), "read once until the hub is written");

        given().contentType("application/json").body("{\"tags\": {\"env\": \"test\"}}")
                .when().patch(hubPath(HUB) + API).then().statusCode(200);
        read = readAgain(hub, read, "tags");
        String group = hubPath(HUB) + "/eventHubEndpoints/events/ConsumerGroups/cg1" + API;
        given().contentType("application/json").body("{\"properties\": {\"name\": \"cg1\"}}")
                .when().put(group).then().statusCode(200);
        read = readAgain(hub, read, "a consumer group created");
        given().when().delete(group).then().statusCode(200);
        read = readAgain(hub, read, "a consumer group deleted");
        putHub(false);
        StoredRouting disabled = readAgain(hub, read, "a PUT");
        assertTrue(disabled.version() > read.version(), "a PUT is a new version of the hub");
        given().when().delete(hubPath(HUB) + API).then().statusCode(200);
        assertTrue(arm.routing(hub).isEmpty(), "a deleted hub has no routing");
    }

    /** The routing as read after {@code write}: a new read, not the one cached before it. */
    private StoredRouting readAgain(IotHubRef hub, StoredRouting before, String write) {
        StoredRouting after = arm.routing(hub).orElseThrow();
        assertNotSame(before.routing(), after.routing(), "the hub is read again after " + write);
        return after;
    }

    @Test
    void disablingTheRouteStopsNewWrites() {
        send("sensor-2", "{\"temperature\": 35}");
        putHub(false);
        send("sensor-2", "{\"temperature\": 36}");
        assertEquals(1, documents().size());
    }
}
