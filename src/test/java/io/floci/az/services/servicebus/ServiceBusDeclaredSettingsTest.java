package io.floci.az.services.servicebus;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * Artemis re-checks every existing queue each time an address setting is added to a running broker,
 * so queues declared in broker.xml must not have theirs added again. Only Docker is mocked, with a
 * fake Jolokia in place of the broker.
 */
@QuarkusTest
@TestProfile(ServiceBusDeclaredSettingsTest.RealModeProfile.class)
@DisplayName("Service Bus: settings declared in broker.xml are not added again at runtime")
class ServiceBusDeclaredSettingsTest {

    public static class RealModeProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-az.services.service-bus.mocked", "false");
        }
    }

    private static final String NAMESPACE = "declared-settings";
    private static final ServiceBusEntityXml.DuplicateDetectionSettings NO_DUPLICATE_DETECTION =
            new ServiceBusEntityXml.DuplicateDetectionSettings(false, 0);
    private static final ServiceBusEntityXml.MessageLifetimeSettings LIFETIME =
            new ServiceBusEntityXml.MessageLifetimeSettings(
                    ServiceBusEntityXml.DEFAULT_MESSAGE_TTL_MILLIS, false);

    @InjectMock
    ContainerLifecycleManager lifecycleManager;

    @Inject
    ServiceBusNamespaceManager namespaceManager;

    private final List<String> jolokiaRequests = new CopyOnWriteArrayList<>();
    private HttpServer jolokia;
    private ServerSocket broker;

    @BeforeEach
    void startNamespace() throws Exception {
        jolokia = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        jolokia.createContext("/console/jolokia", this::answer);
        jolokia.start();
        // The listener only accepts connections; it is not a broker, so readiness is not under test.
        broker = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        ContainerLifecycleManager.EndpointInfo amqp =
                new ContainerLifecycleManager.EndpointInfo("127.0.0.1", broker.getLocalPort());
        ContainerLifecycleManager.EndpointInfo management = new ContainerLifecycleManager.EndpointInfo(
                "127.0.0.1", jolokia.getAddress().getPort());
        when(lifecycleManager.removeIfExistsAndConfirm(anyString())).thenReturn(true);
        when(lifecycleManager.create(any())).thenReturn("container-id");
        when(lifecycleManager.startCreated(anyString(), any()))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("container-id",
                        Map.of(5672, amqp, 5671, amqp, 8161, management), Map.of()));
        try (MockedStatic<ArtemisReadinessProbe> readiness = mockStatic(ArtemisReadinessProbe.class)) {
            namespaceManager.startNamespace(NAMESPACE, 0, 0,
                    Map.of("declared", 3, "topic/Subscriptions/declared", 5));
        }
    }

    @AfterEach
    void stopNamespace() throws Exception {
        namespaceManager.stopNamespace(NAMESPACE);
        broker.close();
        jolokia.stop(0);
    }

    @Test
    void declaredQueueAndSubscriptionKeepTheirBrokerXmlSettings() {
        createQueue("declared", 3);
        namespaceManager.jolokiaCreateSubscription(NAMESPACE, "topic", "declared", "", false, 60, 5,
                NO_DUPLICATE_DETECTION, LIFETIME);

        assertEquals(0, settingsAdded());
    }

    @Test
    void undeclaredQueueGetsItsSettingsAtRuntime() {
        createQueue("undeclared", 3);

        assertEquals(1, settingsAdded());
    }

    @Test
    void queueWithAnotherCountThanDeclaredGetsItsSettingsAtRuntime() {
        createQueue("declared", 4);

        assertEquals(1, settingsAdded());
    }

    @Test
    void settingsChangedAtRuntimeAreAddedAgainWhenChangedBack() {
        createQueue("declared", 3);
        updateQueue("declared", 7);
        updateQueue("declared", 3);

        assertEquals(2, settingsAdded());
    }

    @Test
    void recreatedQueueAndSubscriptionGetTheirSettingsAtRuntime() {
        createQueue("declared", 3);
        namespaceManager.jolokiaDeleteQueue(NAMESPACE, "declared");
        createQueue("declared", 3);
        namespaceManager.jolokiaDeleteSubscription(NAMESPACE, "topic", "declared");
        namespaceManager.jolokiaCreateSubscription(NAMESPACE, "topic", "declared", "", false, 60, 5,
                NO_DUPLICATE_DETECTION, LIFETIME);

        assertEquals(2, settingsAdded());
    }

    private void createQueue(String name, int maxDeliveryCount) {
        namespaceManager.jolokiaCreateQueue(NAMESPACE, name, false, 60, maxDeliveryCount,
                NO_DUPLICATE_DETECTION, LIFETIME);
    }

    private void updateQueue(String name, int maxDeliveryCount) {
        namespaceManager.jolokiaUpdateQueue(NAMESPACE, name, false, 60, maxDeliveryCount,
                NO_DUPLICATE_DETECTION, LIFETIME);
    }

    private long settingsAdded() {
        return jolokiaRequests.stream().filter(request -> request.contains("addAddressSettings")).count();
    }

    private void answer(HttpExchange exchange) throws IOException {
        jolokiaRequests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        byte[] response = "{\"status\":200,\"value\":\"\"}".getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, response.length);
        exchange.getResponseBody().write(response);
        exchange.close();
    }
}
