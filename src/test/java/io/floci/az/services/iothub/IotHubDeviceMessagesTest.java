package io.floci.az.services.iothub;

import io.floci.az.services.iothub.mqtt.IotHubIngress;
import io.floci.az.services.iothub.mqtt.IotHubTelemetry;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.floci.az.services.iothub.IotHubTestClient.*;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Device-to-cloud telemetry over HTTPS, as the device SDKs' HTTP transports send it. Message routing is replaced by
 * a recording ingress, so these check what reaches it; {@code IotHubRouterTest} checks the routing itself.
 */
@QuarkusTest
@DisplayName("IoT Hub device endpoints: telemetry over HTTPS")
class IotHubDeviceMessagesTest {

    private static final String HUB = "devmsg-hub";
    private static final String EVENTS = "/devices/%s/messages/events?api-version=2020-03-13";
    private static final String BATCH = "application/vnd.microsoft.iothub.json";

    private RecordingIngress ingress;

    @BeforeEach
    void setUp() {
        ingress = new RecordingIngress();
        QuarkusMock.installMockForType(ingress, IotHubIngress.class);
        createHub(HUB);
    }

    /** The device's key, creating the device with generated keys when it is not registered yet. */
    private static String key(String deviceId, String which) {
        owner(HUB).body("{\"deviceId\": \"" + deviceId + "\"}").when().put("/devices/" + deviceId + SERVICE_API);
        return owner(HUB).when().get("/devices/" + deviceId + SERVICE_API).then().statusCode(200)
                .extract().path("authentication.symmetricKey." + which);
    }

    private static String deviceToken(String deviceId, String key) {
        return token(host(HUB) + "/devices/" + deviceId, null, key);
    }

    /** A request as the device {@code deviceId} sends it, signed with its primary key. */
    private static RequestSpecification device(String deviceId) {
        return device(deviceId, deviceToken(deviceId, key(deviceId, "primaryKey")));
    }

    private static RequestSpecification device(String deviceId, String token) {
        return given().config(RestAssured.config().encoderConfig(EncoderConfig.encoderConfig()
                        .encodeContentTypeAs(BATCH, ContentType.TEXT)))
                .header("Host", host(HUB)).urlEncodingEnabled(false).header("Authorization", token);
    }

    private static String events(String deviceId) {
        return EVENTS.formatted(deviceId);
    }

    @Test
    void aMessageReachesRoutingWithItsSystemAndApplicationProperties() throws Exception {
        device("d1")
            .contentType("application/json;charset=utf-8")
            .header("iothub-contenttype", "application/json")
            .header("iothub-contentencoding", "utf-8")
            .header("iothub-messageid", "m-1")
            .header("iothub-correlationid", "c-1")
            .header("iothub-userid", "u-1")
            .header("iothub-app-Room", "lab-1")
            .header("iothub-creation-time-utc", "2026-12-03T10:00:00.000Z")
            .header("iothub-to", "/devices/d1/messages/events")
            .body("{\"temperature\": 21.5}")
            .when().post(events("d1")).then().statusCode(204);

        IotHubTelemetry message = ingress.next();
        assertEquals(HUB, message.hub().name());
        assertEquals("d1", message.deviceId());
        assertTrue(message.generationId() != null && message.generationId().matches("\\d+"), message.generationId());
        assertEquals("{\"temperature\": 21.5}", new String(message.body(), StandardCharsets.UTF_8));
        assertEquals(Map.of("ct", "application/json", "ce", "utf-8", "mid", "m-1", "cid", "c-1", "uid", "u-1",
                "ctime", "2026-12-03T10:00:00.000Z"), message.systemProperties());
        assertEquals(Map.of("Room", "lab-1"), message.applicationProperties());
        assertFalse(message.enqueuedTime().isAfter(Instant.now()));
    }

    @Test
    void aBatchReachesRoutingAsOneMessagePerItem() throws Exception {
        String base64 = Base64.getEncoder().encodeToString("first".getBytes(StandardCharsets.UTF_8));
        device("d2")
            .contentType(BATCH)
            .body("""
                    [{"body": "%s", "base64Encoded": true,
                      "properties": {"iothub-app-level": "high", "iothub-messageid": "m-1",
                                     "iothub-app-iothub-creation-time-utc": "2026-12-03T10:00:00.000Z"}},
                     {"body": "%s"},
                     {"body": "second", "base64Encoded": false, "properties": {"iothub-contenttype": "text/plain"}}]
                    """.formatted(base64, base64))
            .when().post(events("d2")).then().statusCode(204);

        IotHubTelemetry first = ingress.next();
        assertEquals("first", new String(first.body(), StandardCharsets.UTF_8));
        assertEquals(Map.of("level", "high"), first.applicationProperties());
        assertEquals(Map.of("mid", "m-1", "ctime", "2026-12-03T10:00:00.000Z"), first.systemProperties(),
                "a batch carries the creation time as an application property, which routing reads as the system one");
        assertEquals("first", new String(ingress.next().body(), StandardCharsets.UTF_8));
        IotHubTelemetry third = ingress.next();
        assertEquals("second", new String(third.body(), StandardCharsets.UTF_8));
        assertEquals("text/plain", third.contentType());
    }

    @Test
    void theSecondaryKeySignsToo() throws Exception {
        String secondary = key("d3", "secondaryKey");
        device("d3", deviceToken("d3", secondary)).body("x").when().post(events("d3")).then().statusCode(204);
        assertEquals("d3", ingress.next().deviceId());
    }

    @Test
    void aRequestTheDeviceDidNotSignIsRefusedWithOneAnswerWhateverTheReason() {
        String key = key("d4", "primaryKey");
        String owner = (String) policy(HUB, "iothubowner").get("primaryKey");
        long past = Instant.now().getEpochSecond() - 1;
        List<String> answers = new ArrayList<>();
        for (RequestSpecification refused : List.of(
                given().header("Host", host(HUB)),
                device("d4", "not a token"),
                device("d4", token(host(HUB), "iothubowner", owner)),
                device("d4", deviceToken("d5", key)),
                device("d4", token(host(HUB) + "/devices/d4", null, key, past)))) {
            answers.add(refused.body("x").when().post(events("d4")).then().statusCode(401)
                .header("iothub-errorcode", "IotHubUnauthorizedAccess").extract().path("Message"));
        }
        // A device that is not registered is refused in the same words, so they do not tell which IDs exist.
        answers.add(device("nobody", "not a token").body("x").when().post(events("nobody")).then().statusCode(401)
            .extract().path("Message"));
        answers.add(device("nobody", deviceToken("nobody", key)).body("x").when().post(events("nobody"))
            .then().statusCode(401).extract().path("Message"));
        assertEquals(1, answers.stream().map(message -> message.substring(message.indexOf(';'))).distinct().count(),
                answers.toString());
        assertEquals(0, ingress.offered.get());
    }

    @Test
    void aDisabledDeviceCannotSend() {
        String key = key("d6", "primaryKey");
        owner(HUB).header("If-Match", "*").body("""
                {"deviceId": "d6", "status": "disabled",
                 "authentication": {"type": "sas", "symmetricKey": {"primaryKey": "%s", "secondaryKey": "%s"}}}"""
                .formatted(key, key(("d6"), "secondaryKey")))
            .when().put("/devices/d6" + SERVICE_API).then().statusCode(200);
        device("d6", deviceToken("d6", key)).body("x").when().post(events("d6"))
            .then().statusCode(401).header("iothub-errorcode", "IotHubUnauthorizedAccess");
        assertEquals(0, ingress.offered.get());
    }

    @Test
    void aMessageOrBatchOver256KbIsRefused() {
        String key = key("d7", "primaryKey");
        String token = deviceToken("d7", key);
        device("d7", token).body(new byte[256 * 1024 + 1]).when().post(events("d7")).then().statusCode(413)
            .header("iothub-errorcode", "MessageTooLarge");
        // The properties count: a body of exactly 256 KB with one property is over.
        device("d7", token).header("iothub-app-k", "v").body(new byte[256 * 1024]).when().post(events("d7"))
            .then().statusCode(413);
        String half = Base64.getEncoder().encodeToString(new byte[150 * 1024]);
        device("d7", token).contentType(BATCH).body("[{\"body\": \"%s\"}, {\"body\": \"%s\"}]".formatted(half, half))
            .when().post(events("d7")).then().statusCode(413);
        // Each message of a batch costs 384 bytes and each property 16 more, as the C SDK budgets them, so a batch
        // of empty messages is bounded too.
        int fits = IotHubDeviceMessages.MAX_MESSAGE_BYTES / IotHubDeviceMessages.BATCH_MESSAGE_OVERHEAD;
        device("d7", token).contentType(BATCH).body(emptyBatch(fits + 1)).when().post(events("d7"))
            .then().statusCode(413).header("iothub-errorcode", "MessageTooLarge");
        assertEquals(0, ingress.offered.get());
        device("d7", token).contentType(BATCH).body(emptyBatch(fits)).when().post(events("d7")).then().statusCode(204);
        assertEquals(fits, ingress.offered.get());
    }

    private static String emptyBatch(int messages) {
        return "[" + String.join(",", Collections.nCopies(messages, "{\"body\": \"\"}")) + "]";
    }

    @Test
    void aBatchThatCannotBeReadIsRefused() {
        String token = deviceToken("d8", key("d8", "primaryKey"));
        for (String batch : new String[] {"not json", "[]", "{}", "[{\"body\": 1}]", "[{\"body\": \"*not base64*\"}]",
                "[{\"body\": \"x\", \"base64Encoded\": \"no\"}]", "[{\"body\": \"eA==\", \"properties\": {\"a\": 1}}]",
                "[{\"body\": \"eA==\"}] [{\"body\": \"eA==\"}]", "[{\"body\": \"eA==\"}] {}",
                "[{\"body\": \"eA==\", \"properties\": {\"iothub-app-place\": \"café\"}}]",
                "[{\"body\": \"eA==\", \"properties\": {\"iothub-app-a b\": \"x\"}}]"}) {
            device("d8", token).contentType(BATCH).body(batch).when().post(events("d8")).then().statusCode(400)
                .header("iothub-errorcode", "ArgumentInvalid");
        }
        assertEquals(0, ingress.offered.get());
    }

    @Test
    void anApplicationPropertyOutsideTheHttpsCharacterSetIsRefused() {
        String token = deviceToken("d10", key("d10", "primaryKey"));
        device("d10", token).header("iothub-app-room", "lab 1").body("x").when().post(events("d10"))
            .then().statusCode(400).header("iothub-errorcode", "ArgumentInvalid");
        device("d10", token).header("iothub-app-room", "lab-1!#$%&'*+.^_`|~").body("x").when().post(events("d10"))
            .then().statusCode(204);
        assertEquals(1, ingress.offered.get());
    }

    @Test
    void aMessageRoutingRefusesIsAnsweredWithAnErrorSoTheDeviceSendsAgain() throws Exception {
        String token = deviceToken("d9", key("d9", "primaryKey"));
        ingress.refuseNext.set(1);
        device("d9", token).body("x").when().post(events("d9")).then().statusCode(500)
            .header("iothub-errorcode", equalTo("ServerError"));
        device("d9", token).body("x").when().post(events("d9")).then().statusCode(204);
        assertEquals("d9", ingress.next().deviceId());
        assertNull(ingress.received.poll(100, TimeUnit.MILLISECONDS));
    }

    @Test
    void telemetryIsSentWithPost() {
        device("d10").when().get(events("d10")).then().statusCode(405);
    }
}
