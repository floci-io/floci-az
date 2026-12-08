package io.floci.az.services.eventgrid;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
@DisplayName("Event Grid: event subscriptions on a system topic")
class EventGridSystemTopicSubscriptionsTest {

    private static final String API = "?api-version=2025-02-15";
    private static final String TOPIC =
        "/subscriptions/sub-sts/resourceGroups/rg-sts/providers/Microsoft.EventGrid/systemTopics/st";
    private static final String SUBS = TOPIC + "/eventSubscriptions";
    private static final String SOURCE =
        "/subscriptions/sub-sts/resourceGroups/rg-sts/providers/Microsoft.Storage/storageAccounts/stssource";
    private static final String SB_TOPIC =
        "/subscriptions/sub-sts/resourceGroups/rg-sts/providers/Microsoft.ServiceBus/namespaces/ns/topics/blobs";

    /** What azurerm's {@code azurerm_eventgrid_system_topic_event_subscription} sends for a Service Bus topic. */
    private static final String SERVICE_BUS_BODY = "{\"properties\":{"
        + "\"destination\":{\"endpointType\":\"ServiceBusTopic\",\"properties\":{\"resourceId\":\"" + SB_TOPIC + "\"}},"
        + "\"filter\":{\"includedEventTypes\":[\"Microsoft.Storage.BlobCreated\"],"
        + "\"subjectBeginsWith\":\"/blobServices/default/containers/uploads/\",\"isSubjectCaseSensitive\":false},"
        + "\"eventDeliverySchema\":\"EventGridSchema\",\"labels\":[]}}";

    private static final String WEBHOOK_BODY = "{\"properties\":{\"destination\":{\"endpointType\":\"WebHook\","
        + "\"properties\":{\"endpointUrl\":\"https://hooks.example.test/blob?code=key\"}}}}";

    @BeforeEach
    void reset() {
        given().post("/_admin/reset").then().statusCode(204);
        given().contentType(ContentType.JSON)
            .body("{\"location\":\"eastus\",\"properties\":{\"source\":\"" + SOURCE + "\","
                + "\"topicType\":\"Microsoft.Storage.StorageAccounts\"}}")
            .when().put(TOPIC + API).then().statusCode(201);
    }

    private static void put(String name, String body, int status) {
        given().contentType(ContentType.JSON).body(body)
            .when().put(SUBS + "/" + name + API)
            .then().statusCode(status);
    }

    @Test
    void aSubscriptionIsStoredAsSentAndReadBack() {
        given().when().get(SUBS + "/blobs" + API).then().statusCode(404);

        put("blobs", SERVICE_BUS_BODY, 201);

        given().when().get(SUBS + "/blobs" + API)
            .then().statusCode(200)
            .body("id", equalTo(TOPIC + "/eventSubscriptions/blobs"))
            .body("name", equalTo("blobs"))
            .body("type", equalTo("Microsoft.EventGrid/systemTopics/eventSubscriptions"))
            .body("properties.provisioningState", equalTo("Succeeded"))
            .body("properties.topic", equalTo(TOPIC))
            .body("properties.destination.endpointType", equalTo("ServiceBusTopic"))
            .body("properties.destination.properties.resourceId", equalTo(SB_TOPIC))
            .body("properties.filter.includedEventTypes[0]", equalTo("Microsoft.Storage.BlobCreated"))
            .body("properties.eventDeliverySchema", equalTo("EventGridSchema"));
    }

    @Test
    void aSecondPutReplacesTheProperties() {
        put("blobs", SERVICE_BUS_BODY, 201);
        put("blobs", WEBHOOK_BODY, 201);
        given().when().get(SUBS + "/blobs" + API)
            .then().statusCode(200)
            .body("properties.destination.endpointType", equalTo("WebHook"))
            .body("properties.filter", nullValue());
    }

    @Test
    void aWebHookIsReadBackWithItsBaseUrlAndItsFullUrlOnlyFromGetFullUrl() {
        given().contentType(ContentType.JSON).body(WEBHOOK_BODY)
            .when().put(SUBS + "/hook" + API)
            .then().statusCode(201)
            .body("properties.destination.properties.endpointUrl", nullValue())
            .body("properties.destination.properties.endpointBaseUrl", equalTo("https://hooks.example.test/blob"));
        given().when().get(SUBS + "/hook" + API)
            .then().statusCode(200)
            .body("properties.destination.properties.endpointUrl", nullValue())
            .body("properties.destination.properties.endpointBaseUrl", equalTo("https://hooks.example.test/blob"));
        given().when().get(SUBS + API)
            .then().statusCode(200)
            .body("value[0].properties.destination.properties.endpointUrl", nullValue());
    }

    @Test
    void theFullUrlIsAnsweredForAWebHookOnlyAndIsA400Otherwise() {
        put("hook", WEBHOOK_BODY, 201);
        put("blobs", SERVICE_BUS_BODY, 201);

        given().when().post(SUBS + "/hook/getFullUrl" + API)
            .then().statusCode(200)
            .body("endpointUrl", equalTo("https://hooks.example.test/blob?code=key"));
        given().when().post(SUBS + "/blobs/getFullUrl" + API)
            .then().statusCode(400);
        given().when().post(SUBS + "/missing/getFullUrl" + API)
            .then().statusCode(404);
    }

    @Test
    void subscriptionsAreListedUnderTheirTopicAndDeleted() {
        put("one", SERVICE_BUS_BODY, 201);
        put("two", WEBHOOK_BODY, 201);

        given().when().get(SUBS + API).then().statusCode(200).body("value", hasSize(2));

        given().when().delete(SUBS + "/one" + API).then().statusCode(200);
        given().when().delete(SUBS + "/one" + API).then().statusCode(204);
        given().when().get(SUBS + API).then().statusCode(200).body("value", hasSize(1));
    }

    @Test
    void deletingTheTopicRemovesItsSubscriptions() {
        put("blobs", SERVICE_BUS_BODY, 201);

        given().when().delete(TOPIC + API).then().statusCode(200);
        given().contentType(ContentType.JSON)
            .body("{\"location\":\"eastus\",\"properties\":{\"source\":\"" + SOURCE + "\","
                + "\"topicType\":\"Microsoft.Storage.StorageAccounts\"}}")
            .when().put(TOPIC + API).then().statusCode(201);

        given().when().get(SUBS + "/blobs" + API).then().statusCode(404);
    }

    @Test
    void aSubscriptionUnderAMissingTopicIsNotFound() {
        String missing = "/subscriptions/sub-sts/resourceGroups/rg-sts/providers/Microsoft.EventGrid/systemTopics/none"
            + "/eventSubscriptions";
        given().contentType(ContentType.JSON).body(SERVICE_BUS_BODY)
            .when().put(missing + "/blobs" + API)
            .then().statusCode(404);
        given().when().get(missing + API).then().statusCode(404);
    }
}
