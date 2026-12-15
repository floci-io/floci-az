package io.floci.az.services.iothub;

import io.floci.az.services.iothub.mqtt.IotHubBrokerManager;
import io.floci.az.services.iothub.mqtt.IotHubIngress;
import io.floci.az.services.iothub.mqtt.IotHubMqttFrontDoor;
import io.floci.az.services.iothub.mqtt.IotHubTelemetry;
import io.floci.az.services.iothub.mqtt.MqttTestPackets;
import io.floci.az.services.iothub.routing.CosmosRouteDestination;
import io.floci.az.services.iothub.routing.IotHubRouter;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.paho.client.mqttv3.IMqttToken;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.floci.az.services.iothub.IotHubTestClient.SERVICE_API;
import static io.floci.az.services.iothub.IotHubTestClient.createHub;
import static io.floci.az.services.iothub.IotHubTestClient.deleteHub;
import static io.floci.az.services.iothub.IotHubTestClient.host;
import static io.floci.az.services.iothub.IotHubTestClient.owner;
import static io.floci.az.services.iothub.IotHubTestClient.token;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Device telemetry over MQTT, end to end: an unmodified MQTT 3.1.1 client (Paho) connects over TLS to floci-az's
 * front door with a device SAS token, and its publishes reach the ingress through the hub's Artemis broker. Two hubs
 * share the class, so their brokers start once.
 *
 * <p>Paho sends no SNI for {@code 127.0.0.1}, and naming the hub there would need DNS for
 * {@code *.azure-devices.net}, so Paho connects by address and the front door takes the hub from the user name. SNI
 * itself is covered with a raw TLS socket.
 */
@QuarkusTest
@TestProfile(IotHubMqttDockerTest.WithMqtt.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("IoT Hub: MQTT telemetry through the TLS front door and the hub's broker (Docker required)")
class IotHubMqttDockerTest {

    /** Turns on MQTT ingress on a free port, with a backlog small enough to fill. */
    public static class WithMqtt implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("%test.floci-az.services.iothub.mqtt.enabled", "true",
                    "%test.floci-az.services.iothub.mqtt.port", "0",
                    "%test.floci-az.services.iothub.mqtt.max-pending-bytes", "262144");
        }
    }

    private static final String HUB1 = "mqtthub1";
    private static final String HUB2 = "mqtthub2";
    private static final Duration START = Duration.ofSeconds(180);
    private static final String BAG = "$.ct=application%2Fjson&$.ce=utf-8&room=lab%201";

    @Inject
    IotHubBrokerManager brokers;

    @Inject
    IotHubMqttFrontDoor frontDoor;

    private RecordingIngress ingress;

    @Inject
    IotHubArmService arm;

    @Inject
    CosmosRouteDestination cosmosRoutes;
    private final List<MqttClient> clients = new ArrayList<>();
    private boolean hubsStarted;
    private SSLContext tls;
    private String caPem;

    @BeforeAll
    void needsDocker() {
        boolean docker = Files.exists(Paths.get("/var/run/docker.sock")) || System.getenv("DOCKER_HOST") != null;
        assumeTrue(docker, "Docker is not available: skipping the hub brokers");
    }

    /** Once, before the first test: RestAssured reaches the app only from the first test on. */
    @BeforeEach
    void startHubs() throws Exception {
        if (hubsStarted) {
            return;
        }
        hubsStarted = true;
        given().post("/_admin/reset").then().statusCode(204);
        createHub(HUB1);
        createHub(HUB2);
        for (String device : List.of("d1", "d2", "lab.sensor-1", "victim", "rotated", "iothub", "activemq.d3")) {
            register(HUB1, device);
        }
        register(HUB2, "d1");
        brokers.awaitIdle(START);
        assertTrue(brokers.broker(HUB1).isPresent(), "hub 1 has no broker: " + brokers.problems());
        assertTrue(brokers.broker(HUB2).isPresent(), "hub 2 has no broker: " + brokers.problems());
        assertTrue(frontDoor.port() > 0, "the front door is not listening: " + frontDoor.problems());
        caPem = frontDoor.caPem();
        tls = trusting(caPem);
    }

    @BeforeEach
    void installIngress() {
        ingress = new RecordingIngress();
        QuarkusMock.installMockForType(ingress, IotHubIngress.class);
    }

    @AfterEach
    void disconnect() {
        for (MqttClient client : clients) {
            try {
                if (client.isConnected()) {
                    client.disconnectForcibly(1000);
                }
                client.close(true);
            } catch (MqttException ignored) {
                // The front door may have closed it already.
            }
        }
        clients.clear();
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private static void register(String hub, String deviceId) {
        owner(hub).body("{\"deviceId\": \"" + deviceId + "\"}").when()
                .put("/devices/" + deviceId + SERVICE_API).then().statusCode(200);
    }

    private static String key(String hub, String deviceId, String which) {
        return owner(hub).when().get("/devices/" + deviceId + SERVICE_API).then().statusCode(200)
                .extract().path("authentication.symmetricKey." + which);
    }

    /** A device token as the Azure IoT SDKs sign it: for {host}/devices/{id}, with the device's key, no skn. */
    private static String deviceToken(String hub, String deviceId, String base64Key, long expiry) {
        return token(host(hub) + "/devices/" + deviceId, null, base64Key, expiry);
    }

    private static String deviceToken(String hub, String deviceId) {
        return deviceToken(hub, deviceId, key(hub, deviceId, "primaryKey"), Instant.now().getEpochSecond() + 3600);
    }

    private static SSLContext trusting(String caPem) throws Exception {
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        trust.setCertificateEntry("floci-az", CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(caPem.getBytes(StandardCharsets.US_ASCII))));
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trust);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, factory.getTrustManagers(), null);
        return context;
    }

    private MqttConnectOptions options(String hub, String deviceId, String password) {
        MqttConnectOptions options = new MqttConnectOptions();
        options.setMqttVersion(MqttConnectOptions.MQTT_VERSION_3_1_1);
        options.setSocketFactory(tls.getSocketFactory());
        // The certificate names *.azure-devices.net, not 127.0.0.1; the chain is still checked.
        options.setHttpsHostnameVerificationEnabled(false);
        options.setUserName(host(hub) + "/" + deviceId + "/?api-version=2021-04-12");
        options.setPassword(password.toCharArray());
        options.setCleanSession(false);
        options.setAutomaticReconnect(false);
        return options;
    }

    private MqttClient client(String clientId) throws MqttException {
        MqttClient client = new MqttClient("ssl://127.0.0.1:" + frontDoor.port(), clientId, new MemoryPersistence());
        clients.add(client);
        return client;
    }

    private MqttClient connect(String hub, String deviceId) throws MqttException {
        return connect(hub, deviceId, deviceId, deviceToken(hub, deviceId));
    }

    private MqttClient connect(String hub, String deviceId, String clientId, String password) throws MqttException {
        MqttClient client = client(clientId);
        client.connect(options(hub, deviceId, password));
        return client;
    }

    /** The CONNACK return code Paho reports for a refused CONNECT. */
    private int refusal(String hub, String deviceId, String clientId, String password) {
        MqttException refused = assertThrows(MqttException.class, () -> connect(hub, deviceId, clientId, password));
        return refused.getReasonCode();
    }

    private static String events(String deviceId) {
        return "devices/" + deviceId + "/messages/events/";
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static void awaitDisconnect(MqttClient client, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (client.isConnected() && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertFalse(client.isConnected(), "the session did not end");
    }

    // ── Telemetry ────────────────────────────────────────────────────────────

    @Test
    @Order(1)
    @DisplayName("QoS 1 and QoS 0 publishes reach the ingress with the device and the decoded property bag")
    void telemetryReachesTheIngress() throws Exception {
        MqttClient device = connect(HUB1, "d1");
        device.publish(events("d1") + BAG, bytes("{\"t\":21.5}"), 1, false);
        device.publish(events("d1"), bytes("plain"), 0, false);

        IotHubTelemetry first = ingress.next();
        assertEquals(HUB1, first.hub().name());
        assertEquals("d1", first.deviceId());
        assertTrue(first.generationId() != null && first.generationId().matches("\\d+"),
                "the broker stamps the generation the front door authenticated: " + first.generationId());
        assertArrayEquals(bytes("{\"t\":21.5}"), first.body());
        assertEquals("application/json", first.contentType());
        assertEquals("utf-8", first.contentEncoding());
        assertEquals(Map.of("room", "lab 1"), first.applicationProperties());

        IotHubTelemetry second = ingress.next();
        assertArrayEquals(bytes("plain"), second.body());
        assertEquals(Map.of(), second.systemProperties());
    }

    @Test
    @Order(2)
    @DisplayName("a device ID with a dot is one device, not two topic levels")
    void aDottedDeviceId() throws Exception {
        connect(HUB1, "lab.sensor-1").publish(events("lab.sensor-1") + "k=v", bytes("x"), 1, false);
        IotHubTelemetry telemetry = ingress.next();
        assertEquals("lab.sensor-1", telemetry.deviceId());
        assertEquals(Map.of("k", "v"), telemetry.applicationProperties());
    }

    @Test
    @Order(3)
    @DisplayName("a publish to another device's topic, over 256 KB or at QoS 2, or a QoS 2 will, closes the connection")
    void anotherDevicesTopic() throws Exception {
        MqttClient device = connect(HUB1, "d1");
        assertThrows(MqttException.class, () -> device.publish(events("d2"), bytes("spoofed"), 1, false));
        awaitDisconnect(device, Duration.ofSeconds(5));
        MqttClient large = connect(HUB1, "d1");
        assertThrows(MqttException.class, () -> large.publish(events("d1"), new byte[256 * 1024 + 1], 1, false));
        awaitDisconnect(large, Duration.ofSeconds(5));
        MqttClient exactlyOnce = connect(HUB1, "d1");
        assertThrows(MqttException.class, () -> exactlyOnce.publish(events("d1"), bytes("qos 2"), 2, false));
        awaitDisconnect(exactlyOnce, Duration.ofSeconds(5));
        MqttConnectOptions qos2Will = options(HUB1, "d1", deviceToken(HUB1, "d1"));
        qos2Will.setWill(events("d1"), bytes("will"), 2, false);
        assertThrows(MqttException.class, () -> client("d1").connect(qos2Will));

        connect(HUB1, "d1").publish(events("d1"), bytes("after"), 1, false);
        assertArrayEquals(bytes("after"), ingress.next().body(), "no refused message may arrive");
    }

    @Test
    @Order(4)
    @DisplayName("a device may subscribe to its own cloud-to-device topic and no other, nor reach the telemetry queue")
    void subscriptions() throws Exception {
        MqttClient device = connect(HUB1, "d1");
        assertEquals(1, granted(device, "devices/d1/messages/devicebound/#"));
        assertEquals(128, granted(device, "devices/d2/messages/devicebound/#"));
        assertEquals(128, granted(device, "#"));
        assertTrue(device.isConnected());
        // A device ID that starts like the broker's own queues is no exception.
        assertEquals(128, granted(connect(HUB1, "activemq.d3"), "devices/victim/messages/devicebound/#"));

        // Each would read the hub's telemetry queue, which exists already: the connection ends instead.
        MqttClient named = connect(HUB1, "iothub");
        granted(named, "telemetry");
        awaitDisconnect(named, Duration.ofSeconds(5));
        MqttClient anycast = connect(HUB1, "d1");
        granted(anycast, "iothub/telemetry");
        awaitDisconnect(anycast, Duration.ofSeconds(5));

        connect(HUB1, "d1").publish(events("d1"), bytes("still delivered"), 1, false);
        assertArrayEquals(bytes("still delivered"), ingress.next().body(), "the telemetry queue is intact");
    }

    private static int granted(MqttClient client, String filter) {
        try {
            IMqttToken token = client.subscribeWithResponse(filter, 1);
            return token.getGrantedQos()[0];
        } catch (MqttException e) {
            return e.getReasonCode();
        }
    }

    @Test
    @Order(5)
    @DisplayName("a message the ingress refuses is offered again")
    void refusedMessagesAreOfferedAgain() throws Exception {
        ingress.refuseNext.set(1);
        connect(HUB1, "d1").publish(events("d1"), bytes("retry me"), 1, false);
        Instant published = Instant.now();
        IotHubTelemetry retried = ingress.next();
        assertArrayEquals(bytes("retry me"), retried.body());
        assertEquals(2, ingress.offered.get());
        // The broker's receipt time, not the retry's a second later.
        assertTrue(retried.enqueuedTime().isBefore(published.plusMillis(500)),
                retried.enqueuedTime() + " is after the publish at " + published);
    }

    @Test
    @Order(8)
    @DisplayName("a refused message waits on the broker while the messages after it are delivered")
    void aRefusedMessageDoesNotHoldUpTheRest() throws Exception {
        ingress.refuseNext.set(1);
        MqttClient device = connect(HUB1, "d1");
        device.publish(events("d1"), bytes("refused once"), 1, false);
        device.publish(events("d1"), bytes("next"), 1, false);

        IotHubTelemetry next = ingress.next();
        IotHubTelemetry retried = ingress.next();
        assertArrayEquals(bytes("next"), next.body(), "the message after the refused one does not wait for it");
        assertArrayEquals(bytes("refused once"), retried.body());
        // Timed between the broker's two offers of the refused message, as the ingress saw them arrive.
        int retry = ingress.offers.indexOf(retried);
        long heldMillis = TimeUnit.NANOSECONDS.toMillis(ingress.offeredAt.get(retry) - ingress.offeredAt.getFirst());
        assertTrue(heldMillis >= 500, "the broker holds a refused message for its redelivery delay, not "
                + heldMillis + " ms");
        assertEquals(ingress.offers.getFirst().id(), retried.id(), "a message offered again keeps its id");
        assertNotEquals(next.id(), retried.id(), "each publish has an id of its own");
    }

    @Test
    @Order(20)
    @DisplayName("a publish routed to a Cosmos DB endpoint is written once, even when it is offered again")
    void aPublishRoutedToCosmosDb() throws Exception {
        String docs = "/mqttroutes-cosmos/dbs/telemetry/colls/readings/docs";
        given().contentType("application/json").body("{\"id\": \"telemetry\"}")
                .post("/mqttroutes-cosmos/dbs").then().statusCode(201);
        given().contentType("application/json")
                .body("{\"id\": \"readings\", \"partitionKey\": {\"paths\": [\"/deviceId\"], \"kind\": \"Hash\"}}")
                .post("/mqttroutes-cosmos/dbs/telemetry/colls").then().statusCode(201);
        given().contentType("application/json").body("""
                {"location": "westus2", "sku": {"name": "S1", "capacity": 1},
                 "properties": {"routing": {
                   "endpoints": {"cosmosDBSqlContainers": [
                     {"name": "store", "endpointUri": "https://mqttroutes.documents.azure.com:443/",
                      "databaseName": "telemetry", "containerName": "readings", "primaryKey": "a2V5",
                      "partitionKeyName": "deviceId", "partitionKeyTemplate": "{deviceid}"}]},
                   "routes": [{"name": "all", "source": "DeviceMessages", "condition": "true",
                               "endpointNames": ["store"], "isEnabled": true}]}}}""")
                .when().put(IotHubTestClient.hubPath(HUB1) + "?api-version=2023-06-30").then().statusCode(201);
        ingress.forward = new IotHubRouter(arm::routing, List.of(cosmosRoutes)) {
        };
        ingress.refuseNextAfterForward.set(1);

        connect(HUB1, "d1").publish(events("d1") + BAG, bytes("{\"t\":40}"), 1, false);
        ingress.next();

        assertEquals(2, ingress.offered.get(), "the first offer was routed, then refused");
        List<Map<String, Object>> written = given().get(docs).then().statusCode(200).extract().path("Documents");
        assertEquals(1, written.size(), "the message offered again replaced its document");
        assertEquals("d1", written.getFirst().get("deviceId"));
        assertEquals(Map.of("t", 40), written.getFirst().get("body"));
    }

    @Test
    @Order(6)
    @DisplayName("a full backlog disconnects the publisher, and every acknowledged message is delivered")
    void aFullBacklog() throws Exception {
        ingress.refuseAll = true;
        MqttClient device = connect(HUB1, "d1");
        byte[] payload = new byte[16 * 1024];
        int acknowledged = 0;
        try {
            for (int i = 0; i < 64; i++) {
                device.publish(events("d1"), payload, 1, false);
                acknowledged++;
            }
        } catch (MqttException full) {
            // What the device sees of FAIL: the connection closes with no PUBACK.
        }
        assertTrue(acknowledged < 64, "a 256 KiB backlog took 1 MiB");
        awaitDisconnect(device, Duration.ofSeconds(5));

        ingress.refuseAll = false;
        for (int i = 0; i < acknowledged; i++) {
            ingress.next();
        }
        assertNull(ingress.received.poll(2, TimeUnit.SECONDS), "a message the broker refused was delivered");
    }

    @Test
    @Order(7)
    @DisplayName("the same device ID connects to two hubs at once, and each hub gets its own telemetry")
    void theSameDeviceOnTwoHubs() throws Exception {
        MqttClient one = connect(HUB1, "d1");
        MqttClient two = connect(HUB2, "d1");
        two.publish(events("d1"), bytes("from hub 2"), 1, false);
        one.publish(events("d1"), bytes("from hub 1"), 1, false);

        Map<String, String> byHub = new HashMap<>();
        for (int i = 0; i < 2; i++) {
            IotHubTelemetry telemetry = ingress.next();
            byHub.put(telemetry.hub().name(), new String(telemetry.body(), StandardCharsets.UTF_8));
        }
        assertEquals(Map.of(HUB1, "from hub 1", HUB2, "from hub 2"), byHub);
        assertTrue(one.isConnected() && two.isConnected());
    }

    // ── Authentication ───────────────────────────────────────────────────────

    @Test
    @Order(10)
    @DisplayName("the secondary key connects; a token the registry refuses, or for no device, gets CONNACK 5")
    void deviceTokens() throws Exception {
        // Which tokens a device's keys sign is IotHubDeviceSasTest's; this checks the front door applies it.
        long later = Instant.now().getEpochSecond() + 600;
        String d1Key = key(HUB1, "d1", "primaryKey");
        assertTrue(connect(HUB1, "d1", "d1", deviceToken(HUB1, "d1", key(HUB1, "d1", "secondaryKey"), later))
                .isConnected(), "the secondary key");
        assertEquals(5, refusal(HUB1, "d1", "d1", deviceToken(HUB1, "d1", key(HUB1, "d2", "primaryKey"), later)),
                "another device's key");
        assertEquals(5, refusal(HUB1, "nobody", "nobody", deviceToken(HUB1, "nobody", d1Key, later)),
                "no such device");
    }

    @Test
    @Order(11)
    @DisplayName("SNI picks the hub, and a user name for another hub is refused")
    void sniPicksTheHub() throws Exception {
        String user = host(HUB1) + "/d1/?api-version=2021-04-12";
        assertEquals(0, rawConnack(host(HUB1), "d1", user, deviceToken(HUB1, "d1")));
        assertEquals(5, rawConnack(host(HUB2), "d1", user, deviceToken(HUB1, "d1")));
    }

    /**
     * Connects with a raw TLS socket naming {@code sni}, sends a CONNECT and reads the CONNACK's return code. Each
     * call has its own TLS context: a resumed session would report the server name it was first made for.
     */
    private int rawConnack(String sni, String clientId, String user, String password) throws Exception {
        try (SSLSocket socket = (SSLSocket) trusting(caPem).getSocketFactory()
                .createSocket("127.0.0.1", frontDoor.port())) {
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setServerNames(List.of(new SNIHostName(sni)));
            socket.setSSLParameters(parameters);
            socket.setSoTimeout(10_000);
            socket.startHandshake();
            byte[] packet = MqttTestPackets.connect(4, 0xC2, clientId, null, user, password);
            socket.getOutputStream().write(packet);
            socket.getOutputStream().flush();
            byte[] connack = socket.getInputStream().readNBytes(4);
            assertEquals(4, connack.length, "no CONNACK");
            assertEquals(0x20, connack[0] & 0xFF, "not a CONNACK");
            return connack[3];
        }
    }

    @Test
    @Order(12)
    @DisplayName("a session ends when its token expires")
    void tokenExpiry() throws Exception {
        MqttClient device = connect(HUB1, "d1", "d1", deviceToken(HUB1, "d1", key(HUB1, "d1", "primaryKey"),
                Instant.now().getEpochSecond() + 3));
        assertTrue(device.isConnected());
        awaitDisconnect(device, Duration.ofSeconds(10));
    }

    @Test
    @Order(13)
    @DisplayName("disabling the device ends its session, and it cannot connect again until it is enabled")
    // The other registry changes that end a session are IotHubDevicesTest's and IotHubMqttSessionsTest's: this
    // checks the session's end closes the device's socket.
    void disablingTheDevice() throws Exception {
        MqttClient device = connect(HUB1, "victim");
        setStatus("victim", "disabled");
        awaitDisconnect(device, Duration.ofSeconds(5));
        assertEquals(5, refusal(HUB1, "victim", "victim", deviceToken(HUB1, "victim")));
        setStatus("victim", "enabled");
        assertTrue(connect(HUB1, "victim").isConnected());
    }

    @Test
    @Order(14)
    @DisplayName("renewing the key that signed a session ends it, and renewing the other key does not")
    // IotHubDevicesTest checks which key renewals end a session; this checks a live socket through the front door.
    void regeneratingTheSigningKey() throws Exception {
        String oldToken = deviceToken(HUB1, "rotated");
        MqttClient device = connect(HUB1, "rotated", "rotated", oldToken);

        String secondary = key(HUB1, "rotated", "secondaryKey");
        regenerate("secondaryKey");
        assertNotEquals(secondary, key(HUB1, "rotated", "secondaryKey"), "the secondary key was not renewed");
        device.publish(events("rotated"), bytes("still connected"), 1, false);
        assertArrayEquals(bytes("still connected"), ingress.next().body());

        String primary = key(HUB1, "rotated", "primaryKey");
        regenerate("primaryKey");
        assertNotEquals(primary, key(HUB1, "rotated", "primaryKey"), "the primary key was not renewed");
        awaitDisconnect(device, Duration.ofSeconds(5));
        assertEquals(5, refusal(HUB1, "rotated", "rotated", oldToken), "a token signed with the old key");
        assertTrue(connect(HUB1, "rotated").isConnected(), "a token signed with the new key");
    }

    private static void regenerate(String policyKey) {
        owner(HUB1).body("{\"policyKey\": \"" + policyKey + "\", \"devices\": [{\"id\": \"rotated\"}]}")
            .when().post("/devices/keys/regenerate" + SERVICE_API).then().statusCode(200);
    }

    private static void setStatus(String deviceId, String status) {
        String primary = key(HUB1, deviceId, "primaryKey");
        String secondary = key(HUB1, deviceId, "secondaryKey");
        owner(HUB1).header("If-Match", "\"*\"").body("{\"deviceId\": \"" + deviceId + "\", \"status\": \"" + status
                + "\", \"authentication\": {\"type\": \"sas\", \"symmetricKey\": {\"primaryKey\": \"" + primary
                + "\", \"secondaryKey\": \"" + secondary + "\"}}}")
            .when().put("/devices/" + deviceId + SERVICE_API).then().statusCode(200);
    }

    @Test
    @Order(18)
    @DisplayName("a client that reaches the broker's own MQTT port, past floci-az, is refused")
    void theBrokerRefusesClientsThatSkipTheFrontDoor() throws Exception {
        IotHubBrokerManager.Broker broker = brokers.broker(HUB1).orElseThrow();
        MqttClient client = new MqttClient("tcp://" + broker.mqtt().host() + ":" + broker.mqtt().port(), "d1",
                new MemoryPersistence());
        clients.add(client);
        MqttConnectOptions options = new MqttConnectOptions();
        options.setMqttVersion(MqttConnectOptions.MQTT_VERSION_3_1_1);
        options.setUserName(host(HUB1) + "/d1/?api-version=2021-04-12");
        assertThrows(MqttException.class, () -> client.connect(options));
    }

    // ── Hub lifecycle (last: it replaces hub 2) ──────────────────────────────

    @Test
    @Order(30)
    @DisplayName("deleting a hub ends its sessions and stops its broker; a hub created again gets a new one")
    void deleteAndRecreate() throws Exception {
        IotHubBrokerManager.Broker before = brokers.broker(HUB2).orElseThrow();
        String oldToken = deviceToken(HUB2, "d1");
        MqttClient device = connect(HUB2, "d1", "d1", oldToken);

        deleteHub(HUB2);
        awaitDisconnect(device, Duration.ofSeconds(5));
        brokers.awaitIdle(START);
        assertTrue(brokers.broker(HUB2).isEmpty());

        createHub(HUB2);
        brokers.awaitIdle(START);
        IotHubBrokerManager.Broker after = brokers.broker(HUB2).orElseThrow();
        assertNotEquals(before.hub().incarnation(), after.hub().incarnation());
        assertNotEquals(before.containerId(), after.containerId());
        assertEquals(5, refusal(HUB2, "d1", "d1", oldToken), "the device went with the old hub");
    }
}
