package io.floci.az.compat;

import com.azure.cosmos.CosmosClient;
import com.azure.cosmos.CosmosContainer;
import com.azure.cosmos.models.CosmosContainerProperties;
import com.azure.cosmos.models.CosmosItemResponse;
import com.azure.cosmos.models.PartitionKey;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code Microsoft.DocumentDB} management plane, driven over raw ARM HTTP as azurerm drives it, and the Java SDK
 * reading and writing what it created.
 *
 * <p>The Java SDK drops the path of its endpoint, so floci-az serves its requests as account
 * {@code devstoreaccount1}: the ARM account here carries that name. The account is not deleted at the end, as its
 * delete would take the other Cosmos suites' data with it; only this test's database is.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("Cosmos DB ARM management plane")
class CosmosArmCompatibilityTest {

    private static final String BASE = EmulatorConfig.httpBase();
    private static final String SUBSCRIPTION = "00000000-0000-0000-0000-000000000001";
    private static final String SUFFIX = UUID.randomUUID().toString().substring(0, 8);
    /** Fixed, unlike the database: the account name is global, so a rerun must update the account, not clash. */
    private static final String RG = "cosmos-arm-rg";
    private static final String ACCOUNT = "devstoreaccount1";
    private static final String DATABASE = "armdb-" + SUFFIX;
    private static final String CONTAINER = "items";
    private static final String API = "?api-version=2024-05-15";

    private static final HttpClient http = HttpClient.newHttpClient();
    private static final ObjectMapper mapper = new ObjectMapper();
    private static CosmosClient client;

    @BeforeAll
    static void setup() throws Exception {
        EmulatorConfig.assumeEmulatorRunning();
        HttpResponse<String> group = put(BASE + "/subscriptions/" + SUBSCRIPTION + "/resourceGroups/" + RG
                + "?api-version=2021-04-01", "{\"location\": \"eastus\"}");
        assertTrue(group.statusCode() == 200 || group.statusCode() == 201, group.body());
        client = EmulatorConfig.buildCosmosClient();
    }

    @AfterAll
    static void cleanup() throws Exception {
        if (client != null) {
            delete(accountUrl("/sqlDatabases/" + DATABASE));
            client.close();
        }
    }

    @Test
    @Order(1)
    @DisplayName("an account is created through ARM as azurerm creates it, and reads Succeeded")
    void createAccount() throws Exception {
        HttpResponse<String> created = put(accountUrl(""),
                "{\"location\": \"eastus\", \"kind\": \"GlobalDocumentDB\", \"properties\": {"
                        + "\"databaseAccountOfferType\": \"Standard\","
                        + " \"consistencyPolicy\": {\"defaultConsistencyLevel\": \"Session\"},"
                        + " \"locations\": [{\"locationName\": \"eastus\", \"failoverPriority\": 0}]}}");
        assertEquals(200, created.statusCode(), created.body());
        JsonNode body = mapper.readTree(created.body());
        assertEquals("Succeeded", body.path("properties").path("provisioningState").asText());
        assertTrue(body.path("properties").path("documentEndpoint").asText().endsWith("/" + ACCOUNT + "-cosmos/"),
                created.body());

        HttpResponse<String> keys = post(accountUrl("/listConnectionStrings"));
        assertEquals(200, keys.statusCode(), keys.body());
        assertEquals("Primary SQL Connection String",
                mapper.readTree(keys.body()).path("connectionStrings").path(0).path("description").asText());
    }

    @Test
    @Order(2)
    @DisplayName("the SDK writes to and reads from a container created through ARM")
    void theSdkUsesAContainerCreatedThroughArm() throws Exception {
        HttpResponse<String> database = put(accountUrl("/sqlDatabases/" + DATABASE),
                "{\"properties\": {\"resource\": {\"id\": \"" + DATABASE + "\"}, \"options\": {}}}");
        assertEquals(200, database.statusCode(), database.body());
        HttpResponse<String> container = put(accountUrl("/sqlDatabases/" + DATABASE + "/containers/" + CONTAINER),
                "{\"properties\": {\"resource\": {\"id\": \"" + CONTAINER + "\", \"partitionKey\":"
                        + " {\"paths\": [\"/category\"], \"kind\": \"Hash\"}}, \"options\": {\"throughput\": 400}}}");
        assertEquals(200, container.statusCode(), container.body());

        CosmosContainer items = client.getDatabase(DATABASE).getContainer(CONTAINER);
        CosmosContainerProperties properties = items.read().getProperties();
        assertEquals("/category", properties.getPartitionKeyDefinition().getPaths().getFirst());

        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", "widget-1");
        item.put("category", "widgets");
        items.createItem(item);
        @SuppressWarnings("rawtypes")
        CosmosItemResponse<Map> read = items.readItem("widget-1", new PartitionKey("widgets"), Map.class);
        assertEquals("widgets", read.getItem().get("category"));
    }

    @Test
    @Order(3)
    @DisplayName("a container the SDK creates is listed through ARM")
    void aContainerTheSdkCreatesIsListedThroughArm() throws Exception {
        client.getDatabase(DATABASE).createContainerIfNotExists("sdk-made", "/pk");

        HttpResponse<String> listed = get(accountUrl("/sqlDatabases/" + DATABASE + "/containers"));
        assertEquals(200, listed.statusCode(), listed.body());
        boolean found = false;
        for (JsonNode entry : mapper.readTree(listed.body()).path("value")) {
            found |= "sdk-made".equals(entry.path("name").asText());
        }
        assertTrue(found, listed.body());
    }

    @Test
    @Order(4)
    @DisplayName("deleting the database through ARM removes it from the SDK's view")
    void deletingTheDatabaseThroughArm() throws Exception {
        assertEquals(204, delete(accountUrl("/sqlDatabases/" + DATABASE)).statusCode());
        boolean listed = client.readAllDatabases().stream().anyMatch(db -> DATABASE.equals(db.getId()));
        assertFalse(listed, "the database deleted through ARM is gone from the data plane");
    }

    private static String accountUrl(String childPath) {
        return BASE + "/subscriptions/" + SUBSCRIPTION + "/resourceGroups/" + RG
                + "/providers/Microsoft.DocumentDB/databaseAccounts/" + ACCOUNT + childPath + API;
    }

    private static HttpResponse<String> get(String url) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> put(String url, String json) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(String url) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> delete(String url) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
