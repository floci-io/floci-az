package io.floci.az.services.eventgrid;

import com.sun.net.httpserver.HttpServer;
import io.floci.az.core.JacksonConfig;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Quarkus-level tests for {@link EventGridHandler}.
 *
 * <p>Covers the ARM control plane (topic CRUD + listKeys), the subscription validation handshake,
 * and end-to-end publish → webhook delivery with subject filtering. A small in-process
 * {@link HttpServer} stands in for the subscriber webhook so deliveries can be asserted without a
 * new dependency.
 */
@QuarkusTest
@DisplayName("EventGridHandler — ARM, publish, and webhook delivery")
class EventGridHandlerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static final String SUB = "test-sub-eventgrid";
    private static final String RG = "test-rg-eventgrid";
    private static final String TOPIC = "orders-topic";
    private static final String API = "?api-version=2025-02-15";
    private static final String TOPIC_SCOPE =
            "/subscriptions/" + SUB + "/resourceGroups/" + RG + "/providers/Microsoft.EventGrid/topics/" + TOPIC;
    private static final String TOPIC_BASE =
            "/subscriptions/" + SUB + "/resourceGroups/" + RG + "/providers/Microsoft.EventGrid/topics/" + TOPIC;

    private static final String ACCOUNT = "devstoreaccount1";
    private static final String STORAGE_ACCOUNT_ID =
            "/subscriptions/" + SUB + "/resourceGroups/" + RG + "/providers/Microsoft.Storage/storageAccounts/" + ACCOUNT;

    private HttpServer webhook;
    private final List<JsonNode> validations = new CopyOnWriteArrayList<>();
    private final List<JsonNode> notifications = new CopyOnWriteArrayList<>();
    private final AtomicInteger failedDeliveries = new AtomicInteger();

    @BeforeEach
    void setUp() throws IOException {
        given().post("/_floci/state/reset").then().statusCode(200);
        validations.clear();
        notifications.clear();
        failedDeliveries.set(0);

        webhook = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        webhook.createContext("/hook", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            JsonNode root = MAPPER.readTree(body);
            JsonNode first = root.isArray() && root.size() > 0 ? root.get(0) : root;
            String validationCode = first.path("data").path("validationCode").asString(null);
            if (validationCode != null) {
                validations.add(first);
                byte[] resp = ("{\"validationResponse\":\"" + validationCode + "\"}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
            } else {
                root.forEach(notifications::add);
                exchange.sendResponseHeaders(200, -1);
            }
            exchange.close();
        });
        webhook.createContext("/fail", exchange -> {
            exchange.getRequestBody().readAllBytes();
            if ("Notification".equals(exchange.getRequestHeaders().getFirst("aeg-event-type"))) {
                failedDeliveries.incrementAndGet();
            }
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        webhook.start();
    }

    @AfterEach
    void tearDown() {
        if (webhook != null) {
            webhook.stop(0);
        }
    }

    private String webhookUrl() {
        return "http://127.0.0.1:" + webhook.getAddress().getPort() + "/hook";
    }

    private void createTopic() {
        given()
            .contentType("application/json")
            .body("{\"location\":\"eastus\",\"properties\":{}}")
            .when().put(TOPIC_BASE + API)
            .then().statusCode(201)
            .body("name", equalTo(TOPIC))
            .body("type", equalTo("Microsoft.EventGrid/topics"))
            .body("properties.provisioningState", equalTo("Succeeded"))
            .body("properties.endpoint", notNullValue());
    }

    private void createSubscription(String subscriptionName, String subjectBeginsWith) {
        String filter = subjectBeginsWith == null ? "{}"
                : "{\"subjectBeginsWith\":\"" + subjectBeginsWith + "\"}";
        String body = "{\"properties\":{"
                + "\"destination\":{\"endpointType\":\"WebHook\",\"properties\":{\"endpointUrl\":\""
                + webhookUrl() + "\"}},"
                + "\"filter\":" + filter + "}}";
        given()
            .contentType("application/json")
            .body(body)
            .when().put(TOPIC_SCOPE + "/providers/Microsoft.EventGrid/eventSubscriptions/" + subscriptionName + API)
            .then().statusCode(201)
            .body("name", equalTo(subscriptionName))
            .body("type", equalTo("Microsoft.EventGrid/eventSubscriptions"))
            .body("properties.destination.properties.endpointUrl", equalTo(webhookUrl()));
    }

    @Test
    void deletingATopicAnswers204AndItReadsBackAs404() {
        createTopic();

        given().when().delete(TOPIC_BASE + API).then().statusCode(204);
        given().when().get(TOPIC_BASE + API).then().statusCode(404);
    }

    @Test
    void anUnsetSubjectFilterReadsBackAsTwoEmptyStrings() {
        createTopic();
        createSubscription("sub-no-filter", null);

        given().when().get(TOPIC_SCOPE + "/providers/Microsoft.EventGrid/eventSubscriptions/sub-no-filter" + API)
            .then().statusCode(200)
            .body("properties.filter.subjectBeginsWith", equalTo(""))
            .body("properties.filter.subjectEndsWith", equalTo(""))
            .body("properties.filter.isSubjectCaseSensitive", equalTo(false));
    }

    @Test
    @DisplayName("a topic whose PUT names no location is created in the public cloud's default, eastus")
    void aTopicWithoutALocationIsCreatedInEastus() {
        given().contentType("application/json").body("{\"properties\":{}}")
            .when().put("/subscriptions/" + SUB + "/resourceGroups/" + RG
                + "/providers/Microsoft.EventGrid/topics/unlocated-topic" + API)
            .then().statusCode(201)
            .body("location", equalTo("eastus"));
    }

    @Test
    @DisplayName("topic listKeys returns key1 and key2")
    void listKeysReturnsBothKeys() {
        createTopic();
        given()
            .when().post(TOPIC_BASE + "/listKeys" + API)
            .then().statusCode(200)
            .body("key1", notNullValue())
            .body("key2", notNullValue());
    }

    @Test
    @DisplayName("a topic with no settings answers the spec's defaults")
    void aTopicWithNoSettingsAnswersTheDefaults() {
        createTopic();
        given().when().get(TOPIC_BASE + API)
            .then().statusCode(200)
            .body("properties.publicNetworkAccess", equalTo("Enabled"))
            .body("properties.disableLocalAuth", equalTo(false))
            .body("properties.inboundIpRules", hasSize(0))
            .body("$", not(hasKey("identity")))
            .body("$", not(hasKey("tags")));
    }

    @Test
    @DisplayName("a topic PUT stores tags, identity, network access, local auth, IP rules and the schema mapping")
    void everyTopicSettingRoundTrips() {
        String body = "{\"location\":\"eastus\",\"tags\":{\"env\":\"dev\"},\"identity\":{\"type\":\"SystemAssigned\"},"
                + "\"properties\":{\"inputSchema\":\"CustomEventSchema\",\"publicNetworkAccess\":\"Disabled\","
                + "\"disableLocalAuth\":true,\"inboundIpRules\":[{\"ipMask\":\"10.0.0.0/16\",\"action\":\"Allow\"}],"
                + "\"inputSchemaMapping\":{\"inputSchemaMappingType\":\"Json\",\"properties\":{"
                + "\"subject\":{\"sourceField\":\"title\"},\"eventType\":{\"defaultValue\":\"Order\"}}}}}";
        String principal = given().contentType("application/json").body(body)
            .when().put(TOPIC_BASE + API)
            .then().statusCode(201)
            .body("identity.principalId", notNullValue())
            .extract().path("identity.principalId");

        given().when().get(TOPIC_BASE + API)
            .then().statusCode(200)
            .body("tags.env", equalTo("dev"))
            .body("identity.type", equalTo("SystemAssigned"))
            .body("identity.principalId", equalTo(principal))
            .body("identity.tenantId", notNullValue())
            .body("properties.publicNetworkAccess", equalTo("Disabled"))
            .body("properties.disableLocalAuth", equalTo(true))
            .body("properties.inboundIpRules[0].ipMask", equalTo("10.0.0.0/16"))
            .body("properties.inboundIpRules[0].action", equalTo("Allow"))
            .body("properties.inputSchemaMapping.inputSchemaMappingType", equalTo("Json"))
            .body("properties.inputSchemaMapping.properties.subject.sourceField", equalTo("title"))
            .body("properties.inputSchemaMapping.properties.eventType.defaultValue", equalTo("Order"));

        given().contentType("application/json").body(body)
            .when().put(TOPIC_BASE + API)
            .then().statusCode(201)
            .body("identity.principalId", equalTo(principal));

        // Regenerating a key keeps every other setting.
        given().contentType("application/json").body("{\"keyName\":\"key2\"}")
            .when().post(TOPIC_BASE + "/regenerateKey" + API)
            .then().statusCode(200);
        given().when().get(TOPIC_BASE + API)
            .then().statusCode(200)
            .body("tags.env", equalTo("dev"))
            .body("identity.principalId", equalTo(principal))
            .body("properties.disableLocalAuth", equalTo(true));
    }

    @Test
    @DisplayName("a topic PATCH merges what it sends and answers 201 with the topic")
    void aPatchMergesOntoTheStoredTopic() {
        given().contentType("application/json")
            .body("{\"location\":\"eastus\",\"tags\":{\"env\":\"dev\"},\"properties\":{\"disableLocalAuth\":true,"
                    + "\"inboundIpRules\":[{\"ipMask\":\"10.0.0.1\",\"action\":\"Allow\"}]}}")
            .when().put(TOPIC_BASE + API)
            .then().statusCode(201);
        String key1 = given().when().post(TOPIC_BASE + "/listKeys" + API).then().extract().path("key1");

        // azurerm sends only what changed, always with a properties object.
        given().contentType("application/json")
            .body("{\"tags\":{\"env\":\"prod\"},\"properties\":{\"publicNetworkAccess\":\"Disabled\"}}")
            .when().patch(TOPIC_BASE + API)
            .then().statusCode(201)
            .body("tags.env", equalTo("prod"))
            .body("properties.provisioningState", equalTo("Succeeded"))
            .body("properties.publicNetworkAccess", equalTo("Disabled"))
            .body("properties.disableLocalAuth", equalTo(true))
            .body("properties.inboundIpRules[0].ipMask", equalTo("10.0.0.1"));

        given().contentType("application/json")
            .body("{\"identity\":{\"type\":\"SystemAssigned\"},"
                    + "\"properties\":{\"disableLocalAuth\":false,\"inboundIpRules\":[]}}")
            .when().patch(TOPIC_BASE + API)
            .then().statusCode(201);

        given().when().get(TOPIC_BASE + API)
            .then().statusCode(200)
            .body("tags.env", equalTo("prod"))
            .body("identity.type", equalTo("SystemAssigned"))
            .body("properties.publicNetworkAccess", equalTo("Disabled"))
            .body("properties.disableLocalAuth", equalTo(false))
            .body("properties.inboundIpRules", hasSize(0))
            .body("location", equalTo("eastus"));
        given().when().post(TOPIC_BASE + "/listKeys" + API).then().body("key1", equalTo(key1));
    }

    @Test
    @DisplayName("a topic's tags reach Resource Graph, so a tag filter finds it")
    void aResourceGraphTagFilterFindsTheTopic() {
        given().contentType("application/json")
            .body("{\"location\":\"eastus\",\"tags\":{\"env\":\"graph\"}}")
            .when().put(TOPIC_BASE + API)
            .then().statusCode(201);

        given().contentType("application/json")
            .body(Map.of("query", "resources | where type =~ 'Microsoft.EventGrid/topics' and tags.env == 'graph'"
                    + " | project name, tags", "subscriptions", List.of(SUB)))
            .when().post("/providers/Microsoft.ResourceGraph/resources?api-version=2024-04-01")
            .then().statusCode(200)
            .body("count", equalTo(1))
            .body("data[0].name", equalTo(TOPIC))
            .body("data[0].tags.env", equalTo("graph"));
    }

    @Test
    @DisplayName("a PATCH of a missing topic is 404, and a misspelt identity type is refused")
    void aPatchOfAMissingTopicIsNotFound() {
        given().contentType("application/json").body("{\"tags\":{}}")
            .when().patch(TOPIC_BASE + API)
            .then().statusCode(404);
        given().contentType("application/json")
            .body("{\"location\":\"eastus\",\"identity\":{\"type\":\"SystemAsigned\"}}")
            .when().put(TOPIC_BASE + API)
            .then().statusCode(400)
            .body("error.code", equalTo("InvalidRequest"));
    }

    @Test
    @DisplayName("creating a webhook subscription runs the validation handshake")
    void subscriptionCreationValidatesWebhook() {
        createTopic();
        createSubscription("sub-validate", null);

        assertEquals(1, validations.size(), "subscriber should receive exactly one validation event");
        assertEquals("Microsoft.EventGrid.SubscriptionValidationEvent",
                validations.get(0).path("eventType").asString());
    }

    @Test
    @DisplayName("every destination type floci-az cannot deliver to is refused by name, and nothing is created")
    void aDestinationTypeThatCannotBeDeliveredToIsRefusedByName() {
        createTopic();
        List<String> undeliverable = List.of("EventHub", "StorageQueue", "HybridConnection", "ServiceBusQueue",
                "ServiceBusTopic", "AzureFunction", "MonitorAlert", "NamespaceTopic");

        for (String endpointType : undeliverable) {
            String path = TOPIC_SCOPE + "/providers/Microsoft.EventGrid/eventSubscriptions/refused-" + endpointType + API;
            given().contentType("application/json")
                .body("{\"properties\":{\"destination\":{\"endpointType\":\"" + endpointType
                        + "\",\"properties\":{\"resourceId\":\"" + STORAGE_ACCOUNT_ID + "\",\"queueName\":\"q1\"}}}}")
                .when().put(path)
                .then().statusCode(400)
                .body("error.code", equalTo("InvalidRequest"))
                .body("error.message", containsString("'" + endpointType + "'"))
                .body("error.message", containsString("Supported endpoint types: WebHook"));

            given().when().get(path).then().statusCode(404);
        }
        assertTrue(validations.isEmpty(), "a refused subscription must not run the validation handshake");
    }

    @Test
    @DisplayName("an endpointUrl does not turn another destination type into a webhook, nor replace a subscription")
    void anEndpointUrlDoesNotTurnAnotherDestinationTypeIntoAWebhook() {
        createTopic();
        createSubscription("sub-kept", null);
        String path = TOPIC_SCOPE + "/providers/Microsoft.EventGrid/eventSubscriptions/sub-kept" + API;

        given().contentType("application/json")
            .body("{\"properties\":{\"destination\":{\"endpointType\":\"StorageQueue\","
                    + "\"properties\":{\"endpointUrl\":\"http://127.0.0.1:1/not-a-queue\"}}}}")
            .when().put(path)
            .then().statusCode(400)
            .body("error.message", containsString("'StorageQueue'"));

        given().when().get(path)
            .then().statusCode(200)
            .body("properties.destination.endpointType", equalTo("WebHook"))
            .body("properties.destination.properties.endpointUrl", equalTo(webhookUrl()));
    }

    @Test
    @DisplayName("published event is delivered to a matching subscription with topic set to the resource id")
    void publishDeliversToMatchingSubscription() throws InterruptedException {
        createTopic();
        createSubscription("sub-all", "/orders");

        String events = "[{"
                + "\"id\":\"evt-1\","
                + "\"subject\":\"/orders/123\","
                + "\"eventType\":\"Order.Created\","
                + "\"eventTime\":\"2026-06-20T00:00:00Z\","
                + "\"dataVersion\":\"1.0\","
                + "\"data\":{\"orderId\":123}"
                + "}]";
        given()
            .contentType("application/json").body(events)
            .when().post("/" + TOPIC + "-eventgrid/api/events")
            .then().statusCode(200);

        JsonNode delivered = awaitNotification();
        assertEquals("Order.Created", delivered.path("eventType").asString());
        assertEquals("/orders/123", delivered.path("subject").asString());
        assertEquals(TOPIC_SCOPE, delivered.path("topic").asString(),
                "delivered event topic must be the topic's full resource id");
        assertEquals("1", delivered.path("metadataVersion").asString());
    }

    @Test
    @DisplayName("subjectBeginsWith filter excludes non-matching events")
    void filterExcludesNonMatchingEvents() throws InterruptedException {
        createTopic();
        createSubscription("sub-filtered", "/orders");

        String events = "[{"
                + "\"id\":\"evt-2\",\"subject\":\"/shipments/9\",\"eventType\":\"Shipment.Created\","
                + "\"eventTime\":\"2026-06-20T00:00:00Z\",\"dataVersion\":\"1.0\",\"data\":{}}]";
        given()
            .contentType("application/json").body(events)
            .when().post("/" + TOPIC + "-eventgrid/api/events")
            .then().statusCode(200);

        // Delivery runs in publish order on one thread, so once a later matching event arrives, a
        // dispatched /shipments event would already have arrived before it.
        publishBarrierEvent("/orders/barrier");
        assertEquals("evt-barrier", awaitNotification().path("id").asString());
        assertEquals(1, notifications.size(), "event under /shipments should not match subjectBeginsWith=/orders");
    }

    @Test
    @DisplayName("a StorageBlob dead-letter destination round-trips on GET")
    void deadLetterDestinationRoundTrips() {
        createTopic();
        String body = "{\"properties\":{"
                + "\"destination\":{\"endpointType\":\"WebHook\",\"properties\":{\"endpointUrl\":\""
                + webhookUrl() + "\"}},"
                + "\"deadLetterDestination\":" + deadLetterJson("dl-roundtrip") + ","
                + "\"deadLetterWithResourceIdentity\":{\"identity\":{\"type\":\"SystemAssigned\"},"
                + "\"deadLetterDestination\":" + deadLetterJson("dl-identity") + "}}}";
        String url = TOPIC_SCOPE + "/providers/Microsoft.EventGrid/eventSubscriptions/sub-dl-echo" + API;
        given().contentType("application/json").body(body)
            .when().put(url)
            .then().statusCode(201);

        given().when().get(url)
            .then().statusCode(200)
            .body("properties.deadLetterDestination.endpointType", equalTo("StorageBlob"))
            .body("properties.deadLetterDestination.properties.resourceId", equalTo(STORAGE_ACCOUNT_ID))
            .body("properties.deadLetterDestination.properties.blobContainerName", equalTo("dl-roundtrip"))
            .body("properties.deadLetterWithResourceIdentity.identity.type", equalTo("SystemAssigned"))
            .body("properties.deadLetterWithResourceIdentity.deadLetterDestination.endpointType",
                    equalTo("StorageBlob"))
            .body("properties.deadLetterWithResourceIdentity.deadLetterDestination.properties.blobContainerName",
                    equalTo("dl-identity"));
    }

    @Test
    @DisplayName("an event that exhausts its attempts is written to the dead-letter container")
    void exhaustedEventIsDeadLetteredToBlob() throws Exception {
        createTopic();
        createContainer("deadletter-eg");
        createFailingSubscription("Orders-DL", "\"deadLetterDestination\":" + deadLetterJson("deadletter-eg") + ",");

        publishOrderEvent("evt-dl-1");

        List<String> blobs = awaitBlobs("deadletter-eg");
        assertEquals(1, blobs.size(), "exactly one dead-letter blob expected");
        String name = blobs.get(0);
        assertTrue(name.matches("ORDERS-DL/\\d{4}/\\d{1,2}/\\d{1,2}/\\d{1,2}/[0-9a-f-]{36}\\.json"),
                "unexpected dead-letter blob name: " + name);

        byte[] content = given().when().get("/" + ACCOUNT + "/deadletter-eg/" + name)
                .then().statusCode(200)
                .extract().asByteArray();
        JsonNode root = MAPPER.readTree(content);
        assertTrue(root.isArray(), "dead-letter blob holds a JSON array");
        assertEquals(1, root.size());
        JsonNode event = root.get(0);
        assertEquals("evt-dl-1", event.path("id").asString());
        assertEquals("Order.Created", event.path("eventType").asString());
        assertEquals(TOPIC_SCOPE, event.path("topic").asString());
        assertEquals(123, event.path("data").path("orderId").asInt());
        assertEquals("MaxDeliveryAttemptsExceeded", event.path("deadLetterReason").asString());
        assertEquals(2, event.path("deliveryAttempts").asInt());
        assertEquals("Busy", event.path("lastDeliveryOutcome").asString());
        assertEquals(500, event.path("lastHttpStatusCode").asInt());
        assertTrue(event.hasNonNull("publishTime"));
        assertTrue(event.hasNonNull("lastDeliveryAttemptTime"));
    }

    @Test
    @DisplayName("without a dead-letter destination an exhausted event is dropped and nothing is written")
    void exhaustedEventWithoutDeadLetterIsDropped() throws InterruptedException {
        createTopic();
        createContainer("deadletter-none");
        createFailingSubscription("orders-nodl", "");

        publishOrderEvent("evt-dl-2");

        for (int i = 0; i < 50 && failedDeliveries.get() < 2; i++) {
            Thread.sleep(100);
        }
        assertEquals(2, failedDeliveries.get(), "both attempts should reach the failing endpoint");
        // The last attempt drops or dead-letters the event on the delivery thread, before the thread
        // runs the barrier's delivery, so the barrier arriving means that decision is made.
        createSubscription("barrier", "/barrier");
        publishBarrierEvent("/barrier/1");
        assertEquals("evt-barrier", awaitNotification().path("id").asString());
        assertTrue(listBlobs("deadletter-none").isEmpty(), "no blob may be written without a dead-letter destination");
    }

    @Test
    @DisplayName("an identity-only dead-letter destination receives the exhausted event")
    void exhaustedEventIsDeadLetteredToTheIdentityOnlyDestination() throws Exception {
        createTopic();
        createContainer("deadletter-identity");
        createFailingSubscription("orders-identity",
                "\"deadLetterWithResourceIdentity\":{\"identity\":{\"type\":\"SystemAssigned\"},"
                        + "\"deadLetterDestination\":" + deadLetterJson("deadletter-identity") + "},");

        publishOrderEvent("evt-dl-identity");

        List<String> blobs = awaitBlobs("deadletter-identity");
        assertEquals(1, blobs.size(), "exactly one dead-letter blob expected");
        assertTrue(blobs.get(0).startsWith("ORDERS-IDENTITY/"), "unexpected dead-letter blob name: " + blobs.get(0));
        JsonNode event = readDeadLetteredEvent("deadletter-identity", blobs.get(0));
        assertEquals("evt-dl-identity", event.path("id").asString());
        assertEquals("MaxDeliveryAttemptsExceeded", event.path("deadLetterReason").asString());
        assertEquals(2, event.path("deliveryAttempts").asInt());
    }

    @Test
    @DisplayName("a CloudEvents subscription dead-letters the CloudEvent with lower-case dead-letter attributes")
    void exhaustedCloudEventIsDeadLetteredWithLowerCaseAttributes() throws Exception {
        createTopic();
        createContainer("deadletter-cloud");
        createFailingSubscription("orders-cloud", "\"eventDeliverySchema\":\"CloudEventSchemaV1_0\","
                + "\"deadLetterDestination\":" + deadLetterJson("deadletter-cloud") + ",");

        publishOrderEvent("evt-dl-cloud");

        List<String> blobs = awaitBlobs("deadletter-cloud");
        assertEquals(1, blobs.size(), "exactly one dead-letter blob expected");
        JsonNode event = readDeadLetteredEvent("deadletter-cloud", blobs.get(0));
        assertEquals("evt-dl-cloud", event.path("id").asString());
        assertEquals("1.0", event.path("specversion").asString());
        assertEquals("Order.Created", event.path("type").asString());
        assertEquals(TOPIC_SCOPE, event.path("source").asString());
        assertEquals(123, event.path("data").path("orderId").asInt());
        assertEquals("MaxDeliveryAttemptsExceeded", event.path("deadletterreason").asString());
        assertEquals(2, event.path("deliveryattempts").asInt());
        assertEquals("Busy", event.path("lastdeliveryoutcome").asString());
        assertTrue(event.hasNonNull("publishtime"));
        assertFalse(event.has("deadLetterReason"), "CloudEvents dead-letter attributes are lower case");
        assertFalse(event.has("deliveryAttempts"), "CloudEvents dead-letter attributes are lower case");
    }

    @Test
    @DisplayName("a dead-letter destination whose container does not exist drops the event")
    void exhaustedEventForAMissingContainerIsDropped() throws Exception {
        createTopic();
        createFailingSubscription("orders-missing",
                "\"deadLetterDestination\":" + deadLetterJson("deadletter-missing") + ",");

        publishOrderEvent("evt-dl-missing");
        awaitFailedDeliveries(2);

        // Delivery runs on one thread, so once the next event is dead-lettered the first has been dropped.
        createContainer("deadletter-present");
        createFailingSubscription("orders-present",
                "\"deadLetterDestination\":" + deadLetterJson("deadletter-present") + ",");
        publishOrderEvent("evt-dl-present");

        List<String> blobs = awaitBlobs("deadletter-present");
        assertEquals(1, blobs.size(), "delivery must keep working after an event was dropped");
        assertEquals("evt-dl-present", readDeadLetteredEvent("deadletter-present", blobs.get(0)).path("id").asString());
        assertTrue(listBlobs("deadletter-missing").isEmpty(), "nothing may be written for a missing container");
    }

    @Test
    @DisplayName("a retry queued before a reset is cancelled and never dead-letters into a recreated container")
    void resetCancelsQueuedRetries() throws Exception {
        createTopic();
        createContainer("deadletter-reset");
        createFailingSubscription("orders-reset", "/fail", 3,
                "\"deadLetterDestination\":" + deadLetterJson("deadletter-reset") + ",");

        publishOrderEvent("evt-before-reset");
        awaitFailedDeliveries(1);

        given().post("/_floci/state/reset").then().statusCode(200);
        createContainer("deadletter-reset");

        // Left alone, the two remaining attempts (200 ms and 400 ms backoff) would dead-letter well within this window.
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500);
        while (System.nanoTime() < deadline) {
            assertTrue(listBlobs("deadletter-reset").isEmpty(),
                    "an event published before the reset must not reach a container created after it");
            Thread.sleep(100);
        }
    }

    @Test
    @DisplayName("a delivery in flight during a reset does not dead-letter into a recreated container")
    void resetStopsAnInFlightDeliveryFromDeadLettering() throws Exception {
        CountDownLatch attemptStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        webhook.createContext("/slow", exchange -> {
            exchange.getRequestBody().readAllBytes();
            if ("Notification".equals(exchange.getRequestHeaders().getFirst("aeg-event-type"))) {
                attemptStarted.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        createTopic();
        createContainer("deadletter-inflight");
        createFailingSubscription("orders-inflight", "/slow", 1,
                "\"deadLetterDestination\":" + deadLetterJson("deadletter-inflight") + ",");

        try {
            publishOrderEvent("evt-in-flight");
            assertTrue(attemptStarted.await(5, TimeUnit.SECONDS), "the delivery attempt should reach the webhook");

            given().post("/_floci/state/reset").then().statusCode(200);
            createContainer("deadletter-inflight");
        } finally {
            release.countDown();
        }

        // Delivery runs on one thread, so the pre-reset attempt has finished before this event is dead-lettered.
        createTopic();
        createFailingSubscription("orders-after-reset",
                "\"deadLetterDestination\":" + deadLetterJson("deadletter-inflight") + ",");
        publishOrderEvent("evt-after-reset");

        List<String> blobs = awaitBlobs("deadletter-inflight");
        assertEquals(1, blobs.size(), "only the event published after the reset may be dead-lettered");
        assertEquals("evt-after-reset",
                readDeadLetteredEvent("deadletter-inflight", blobs.get(0)).path("id").asString());
    }

    private static String deadLetterJson(String container) {
        return "{\"endpointType\":\"StorageBlob\",\"properties\":{\"resourceId\":\"" + STORAGE_ACCOUNT_ID
                + "\",\"blobContainerName\":\"" + container + "\"}}";
    }

    private void createContainer(String container) {
        given().when().put("/" + ACCOUNT + "/" + container + "?restype=container")
            .then().statusCode(201);
    }

    private void createFailingSubscription(String name, String extraProperties) {
        createFailingSubscription(name, "/fail", 2, extraProperties);
    }

    private void createFailingSubscription(String name, String path, int maxDeliveryAttempts,
                                           String extraProperties) {
        String failUrl = "http://127.0.0.1:" + webhook.getAddress().getPort() + path;
        String body = "{\"properties\":{" + extraProperties
                + "\"destination\":{\"endpointType\":\"WebHook\",\"properties\":{\"endpointUrl\":\""
                + failUrl + "\"}},"
                + "\"retryPolicy\":{\"maxDeliveryAttempts\":" + maxDeliveryAttempts
                + ",\"eventTimeToLiveInMinutes\":1440}}}";
        given().contentType("application/json").body(body)
            .when().put(TOPIC_SCOPE + "/providers/Microsoft.EventGrid/eventSubscriptions/" + name + API)
            .then().statusCode(201);
    }

    private void publishOrderEvent(String id) {
        String events = "[{\"id\":\"" + id + "\",\"subject\":\"/orders/123\",\"eventType\":\"Order.Created\","
                + "\"eventTime\":\"2026-06-20T00:00:00Z\",\"dataVersion\":\"1.0\",\"data\":{\"orderId\":123}}]";
        given().contentType("application/json").body(events)
            .when().post("/" + TOPIC + "-eventgrid/api/events")
            .then().statusCode(200);
    }

    /** An event published after the one under test, whose delivery marks the delivery thread as past it. */
    private void publishBarrierEvent(String subject) {
        String events = "[{\"id\":\"evt-barrier\",\"subject\":\"" + subject + "\",\"eventType\":\"Barrier\","
                + "\"eventTime\":\"2026-06-20T00:00:00Z\",\"dataVersion\":\"1.0\",\"data\":{}}]";
        given().contentType("application/json").body(events)
            .when().post("/" + TOPIC + "-eventgrid/api/events")
            .then().statusCode(200);
    }

    private List<String> listBlobs(String container) {
        return given().when().get("/" + ACCOUNT + "/" + container + "?restype=container&comp=list")
                .then().statusCode(200)
                .extract().xmlPath().getList("EnumerationResults.Blobs.Blob.Name", String.class);
    }

    private JsonNode readDeadLetteredEvent(String container, String blobName) throws IOException {
        byte[] content = given().when().get("/" + ACCOUNT + "/" + container + "/" + blobName)
                .then().statusCode(200)
                .extract().asByteArray();
        JsonNode root = MAPPER.readTree(content);
        assertTrue(root.isArray(), "dead-letter blob holds a JSON array");
        assertEquals(1, root.size());
        return root.get(0);
    }

    private void awaitFailedDeliveries(int expected) throws InterruptedException {
        for (int i = 0; i < 50 && failedDeliveries.get() < expected; i++) {
            Thread.sleep(100);
        }
        assertTrue(failedDeliveries.get() >= expected,
                "expected " + expected + " failed delivery attempt(s) within the timeout");
    }

    private List<String> awaitBlobs(String container) throws InterruptedException {
        List<String> blobs = listBlobs(container);
        for (int i = 0; i < 50 && blobs.isEmpty(); i++) {
            Thread.sleep(100);
            blobs = listBlobs(container);
        }
        assertTrue(!blobs.isEmpty(), "expected a dead-letter blob within the timeout");
        return blobs;
    }

    private JsonNode awaitNotification() throws InterruptedException {
        for (int i = 0; i < 50 && notifications.isEmpty(); i++) {
            Thread.sleep(100);
        }
        assertTrue(!notifications.isEmpty(), "expected a delivered notification within the timeout");
        return notifications.get(0);
    }

    @Test
    @DisplayName("The topics type segment matches in any case")
    void theTopicsTypeSegmentMatchesInAnyCase() {
        given()
            .contentType("application/json")
            .body("{\"location\":\"eastus\",\"properties\":{}}")
            .when().put("/subscriptions/" + SUB + "/resourceGroups/" + RG + "/providers/Microsoft.EventGrid/Topics/"
                    + TOPIC + API)
            .then().statusCode(201)
            .body("name", equalTo(TOPIC))
            .body("type", equalTo("Microsoft.EventGrid/topics"));

        given().when().get(TOPIC_BASE + API)
            .then().statusCode(200)
            .body("name", equalTo(TOPIC));
        given().when().get("/subscriptions/" + SUB + "/providers/Microsoft.EventGrid/TOPICS" + API)
            .then().statusCode(200)
            .body("value[0].name", equalTo(TOPIC));
    }
}
