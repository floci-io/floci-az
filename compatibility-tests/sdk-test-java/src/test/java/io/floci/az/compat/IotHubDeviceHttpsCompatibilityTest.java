package io.floci.az.compat;

import com.azure.cosmos.CosmosClient;
import com.azure.cosmos.CosmosContainer;
import com.azure.cosmos.models.CosmosQueryRequestOptions;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.azure.sdk.iot.device.ClientOptions;
import com.microsoft.azure.sdk.iot.device.DeviceClient;
import com.microsoft.azure.sdk.iot.device.IotHubClientProtocol;
import com.microsoft.azure.sdk.iot.device.IotHubStatusCode;
import com.microsoft.azure.sdk.iot.device.Message;
import com.microsoft.azure.sdk.iot.device.ProxySettings;
import com.microsoft.azure.sdk.iot.device.exceptions.IotHubClientException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * IoT Hub device-to-cloud telemetry over the Java device SDK's HTTPS transport ({@code iot-device-client}).
 *
 * <p>The SDK builds the request itself: the URL, the device SAS token, the {@code iothub-app-*} and system property
 * headers of one message, and the {@code application/vnd.microsoft.iothub.json} body of a batch. These tests pin what
 * floci-az accepts from it.
 *
 * <p>The SDK always calls {@code https://{hub}.azure-devices.net:443}. It is sent through a small HTTP CONNECT proxy
 * in this test, which tunnels that host to floci-az, so the TLS server name, the certificate check, the {@code Host}
 * header and the token's audience are the ones a device uses. Needs a floci-az with
 * {@code FLOCI_AZ_TLS_ENABLED=true}; no Docker.
 */
@DisplayName("IoT Hub device SDK telemetry over HTTPS")
class IotHubDeviceHttpsCompatibilityTest {

    private static final String BASE = EmulatorConfig.httpBase();
    private static final String SUB = "00000000-0000-0000-0000-000000000001";
    private static final String RG = "sdk-test-rg-iothub-https";
    private static final String HUB = "sdk-test-iothub-" + UUID.randomUUID().toString().substring(0, 8);
    private static final String HUB_HOST = HUB + ".azure-devices.net";
    private static final String ARM_API = "2023-06-30";
    private static final String SERVICE_API = "2021-04-12";
    private static final int SEND_TIMEOUT_MILLIS = 30_000;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient ARM = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    private static TunnelProxy proxy;
    private static SSLContext sslContext;
    private static HttpClient hubClient;
    private static String ownerKey;

    @BeforeAll
    static void setUp() throws Exception {
        EmulatorConfig.assumeEmulatorRunning();
        HttpResponse<String> cert = ARM.send(HttpRequest.newBuilder(URI.create(BASE + "/_floci/tls-cert")).build(),
                HttpResponse.BodyHandlers.ofString());
        assumeTrue(cert.statusCode() == 200 && cert.body().contains("BEGIN CERTIFICATE"),
                "needs a floci-az with FLOCI_AZ_TLS_ENABLED=true");
        sslContext = trusting(cert.body());
        URI floci = URI.create(BASE);
        proxy = new TunnelProxy(HUB_HOST, floci.getHost(), floci.getPort());
        hubClient = HttpClient.newBuilder()
                .proxy(ProxySelector.of(proxy.address()))
                .sslContext(sslContext)
                .connectTimeout(Duration.ofSeconds(10))
                .build();

        arm("PUT", BASE + "/subscriptions/" + SUB + "/resourcegroups/" + RG + "?api-version=2021-04-01",
                "{\"location\": \"westus2\"}");
        arm("PUT", hubUrl(), "{\"location\": \"westus2\", \"sku\": {\"name\": \"S1\", \"capacity\": 1},"
                + " \"properties\": {}}");
        JsonNode keys = JSON.readTree(arm("POST", hubUrl("/listkeys"), ""));
        for (JsonNode key : keys.get("value")) {
            if ("iothubowner".equals(key.get("keyName").asText())) {
                ownerKey = key.get("primaryKey").asText();
            }
        }
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (proxy != null) {
            arm("DELETE", hubUrl(), null);
            proxy.close();
        }
    }

    @Test
    void aDeviceSendsOneMessageWithItsProperties() throws Exception {
        DeviceClient client = deviceClient("https-device-1", register("https-device-1"));
        try {
            client.open(false);
            Message message = new Message("{\"temperature\": 21.5}");
            message.setContentType("application/json");
            message.setContentEncoding("utf-8");
            message.setMessageId("m-1");
            message.setCorrelationId("c-1");
            message.setProperty("room", "lab-1");
            // Returns once floci-az answered 204; any other answer throws with its status.
            client.sendEvent(message, SEND_TIMEOUT_MILLIS);
            client.sendEvent(new Message("plain"), SEND_TIMEOUT_MILLIS);
        } finally {
            client.close();
        }
    }

    @Test
    void aDeviceSendsABatch() throws Exception {
        DeviceClient client = deviceClient("https-device-2", register("https-device-2"));
        try {
            client.open(false);
            Message first = new Message("{\"level\": 1}");
            first.setContentType("application/json");
            first.setProperty("level", "high");
            Message second = new Message(new byte[] {0, 1, 2, (byte) 0xff});
            second.setMessageId("m-2");
            client.sendEvents(List.of(first, second), SEND_TIMEOUT_MILLIS);
        } finally {
            client.close();
        }
    }

    @Test
    void aTokenSignedWithAnotherKeyIsRefused() throws Exception {
        register("https-device-3");
        String otherKey = Base64.getEncoder()
                .encodeToString(UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8));
        DeviceClient client = deviceClient("https-device-3", otherKey);
        try {
            client.open(false);
            IotHubClientException refused = assertThrows(IotHubClientException.class,
                    () -> client.sendEvent(new Message("denied"), SEND_TIMEOUT_MILLIS));
            assertEquals(IotHubStatusCode.UNAUTHORIZED, refused.getStatusCode());
        } finally {
            client.close();
        }
    }

    /**
     * A route to a Cosmos DB endpoint: the device SDK sends, and the Cosmos DB SDK reads the document from the
     * container the endpoint names. The SDK's client reaches floci-az's default account, {@code devstoreaccount1}.
     */
    @Test
    void aMessageRoutedToCosmosDbIsReadByTheCosmosSdk() throws Exception {
        String database = "iothub-routes-" + UUID.randomUUID().toString().substring(0, 8);
        try (CosmosClient cosmos = EmulatorConfig.buildCosmosClient()) {
            cosmos.createDatabaseIfNotExists(database);
            cosmos.getDatabase(database).createContainerIfNotExists("readings", "/deviceId");
            CosmosContainer readings = cosmos.getDatabase(database).getContainer("readings");
            try {
                routeToCosmos(database, true);
                DeviceClient client = deviceClient("https-device-4", register("https-device-4"));
                try {
                    client.open(false);
                    client.sendEvent(jsonMessage("{\"temperature\": 35}"), SEND_TIMEOUT_MILLIS);
                    client.sendEvent(jsonMessage("{\"temperature\": 20}"), SEND_TIMEOUT_MILLIS);

                    List<JsonNode> written = routedDocuments(readings);
                    assertEquals(1, written.size(), "only the hot reading matches the route");
                    assertEquals(35, written.get(0).at("/body/temperature").asInt());
                    assertEquals("application/json", written.get(0).at("/systemProperties/contentType").asText());

                    routeToCosmos(database, false);
                    client.sendEvent(jsonMessage("{\"temperature\": 36}"), SEND_TIMEOUT_MILLIS);
                    assertEquals(1, routedDocuments(readings).size(), "a disabled route writes nothing");
                } finally {
                    client.close();
                }
            } finally {
                cosmos.getDatabase(database).delete();
            }
        }
    }

    /** Puts the hub again, with a route of hot readings to the Cosmos DB container {@code database/readings}. */
    private static void routeToCosmos(String database, boolean enabled) throws Exception {
        arm("PUT", hubUrl(), """
                {"location": "westus2", "sku": {"name": "S1", "capacity": 1},
                 "properties": {"routing": {
                   "endpoints": {"cosmosDBSqlContainers": [
                     {"name": "store", "endpointUri": "https://devstoreaccount1.documents.azure.com:443/",
                      "databaseName": "%s", "containerName": "readings", "primaryKey": "a2V5",
                      "partitionKeyName": "deviceId", "partitionKeyTemplate": "{deviceid}"}]},
                   "routes": [{"name": "hot", "source": "DeviceMessages", "condition": "$body.temperature > 30",
                               "endpointNames": ["store"], "isEnabled": %s}]}}}""".formatted(database, enabled));
    }

    private static Message jsonMessage(String body) {
        Message message = new Message(body);
        message.setContentType("application/json");
        message.setContentEncoding("utf-8");
        return message;
    }

    private static List<JsonNode> routedDocuments(CosmosContainer container) {
        return container.queryItems("SELECT * FROM c WHERE c.deviceId = 'https-device-4'",
                new CosmosQueryRequestOptions(), JsonNode.class).stream().toList();
    }

    private static DeviceClient deviceClient(String deviceId, String key) {
        ClientOptions options = ClientOptions.builder()
                .sslContext(sslContext)
                .proxySettings(new ProxySettings(new Proxy(Proxy.Type.HTTP, proxy.address())))
                .build();
        return new DeviceClient("HostName=" + HUB_HOST + ";DeviceId=" + deviceId + ";SharedAccessKey=" + key,
                IotHubClientProtocol.HTTPS, options);
    }

    /** Creates the device on the hub's service API and answers the primary key floci-az generated for it. */
    private static String register(String deviceId) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("https://" + HUB_HOST + "/devices/" + deviceId + "?api-version=" + SERVICE_API))
                .header("Authorization", sas(HUB_HOST, ownerKey, "iothubowner"))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("{\"deviceId\": \"" + deviceId + "\"}"))
                .build();
        HttpResponse<String> created = hubClient.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, created.statusCode(), created.body());
        return JSON.readTree(created.body()).at("/authentication/symmetricKey/primaryKey").asText();
    }

    /** A SAS token as the Azure IoT SDKs sign it. */
    private static String sas(String resource, String key, String policy) throws Exception {
        String audience = URLEncoder.encode(resource, StandardCharsets.UTF_8);
        long expiry = Instant.now().plusSeconds(3600).getEpochSecond();
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(Base64.getDecoder().decode(key), "HmacSHA256"));
        byte[] signature = mac.doFinal((audience + "\n" + expiry).getBytes(StandardCharsets.UTF_8));
        return "SharedAccessSignature sr=" + audience
                + "&sig=" + URLEncoder.encode(Base64.getEncoder().encodeToString(signature), StandardCharsets.UTF_8)
                + "&se=" + expiry + "&skn=" + policy;
    }

    private static String hubUrl() {
        return hubUrl("");
    }

    private static String hubUrl(String suffix) {
        return BASE + "/subscriptions/" + SUB + "/resourceGroups/" + RG + "/providers/Microsoft.Devices/IotHubs/"
                + HUB + suffix + "?api-version=" + ARM_API;
    }

    private static String arm(String method, String url, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .header("Authorization", "Bearer fake")
                .header("Content-Type", "application/json")
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body))
                .timeout(Duration.ofSeconds(30))
                .build();
        HttpResponse<String> response = ARM.send(request, HttpResponse.BodyHandlers.ofString());
        if (!"DELETE".equals(method) && response.statusCode() >= 300) {
            throw new IllegalStateException(method + " " + url + " answered " + response.statusCode() + ": "
                    + response.body());
        }
        return response.body();
    }

    private static SSLContext trusting(String pem) throws Exception {
        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("floci-az", CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(pem.getBytes(StandardCharsets.UTF_8))));
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trust);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, factory.getTrustManagers(), null);
        return context;
    }

    /**
     * An HTTP CONNECT proxy on the loopback interface that tunnels {@code {hub host}:443}, and nothing else, to
     * floci-az, as a DNS entry pointing the hub's host at floci-az would.
     */
    private static final class TunnelProxy implements AutoCloseable {

        private final ServerSocket server;
        private final String tunnelledHost;
        private final String targetHost;
        private final int targetPort;

        TunnelProxy(String tunnelledHost, String targetHost, int targetPort) throws IOException {
            this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            this.tunnelledHost = tunnelledHost;
            this.targetHost = targetHost;
            this.targetPort = targetPort;
            Thread.ofVirtual().start(this::accept);
        }

        InetSocketAddress address() {
            return new InetSocketAddress(server.getInetAddress(), server.getLocalPort());
        }

        private void accept() {
            while (!server.isClosed()) {
                try {
                    Socket client = server.accept();
                    Thread.ofVirtual().start(() -> tunnel(client));
                } catch (IOException e) {
                    return;
                }
            }
        }

        private void tunnel(Socket client) {
            try (client) {
                InputStream fromClient = client.getInputStream();
                OutputStream toClient = client.getOutputStream();
                String requestLine = readLine(fromClient);
                while (!readLine(fromClient).isEmpty()) {
                    // The CONNECT request's headers say nothing the tunnel needs.
                }
                if (!("CONNECT " + tunnelledHost + ":443 HTTP/1.1").equals(requestLine)) {
                    toClient.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n"
                            .getBytes(StandardCharsets.US_ASCII));
                    return;
                }
                try (Socket upstream = new Socket(targetHost, targetPort)) {
                    toClient.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    toClient.flush();
                    Thread upload = Thread.ofVirtual().start(() -> pump(fromClient, upstream));
                    pump(upstream.getInputStream(), client);
                    upload.join();
                }
            } catch (IOException e) {
                // The device or floci-az closed the connection.
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private static void pump(InputStream from, Socket to) {
            try {
                from.transferTo(to.getOutputStream());
                to.shutdownOutput();
            } catch (IOException e) {
                // The other side closed the connection.
            }
        }

        /** One CRLF-terminated line of the CONNECT request, read a byte at a time so no tunnelled byte is consumed. */
        private static String readLine(InputStream in) throws IOException {
            StringBuilder line = new StringBuilder();
            int b;
            while ((b = in.read()) != -1 && b != '\n') {
                if (b != '\r') {
                    line.append((char) b);
                }
            }
            return line.toString();
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }
}
