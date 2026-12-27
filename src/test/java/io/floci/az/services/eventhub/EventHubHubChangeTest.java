package io.floci.az.services.eventhub;

import com.sun.net.httpserver.HttpServer;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.services.eventhub.ArtemisConfigGenerator.EntitySpec;
import io.floci.az.services.eventhub.ArtemisManagement.Call;
import io.floci.core.json.CoreJackson;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * What a change to an event hub does to a running broker: it creates what broker.xml would have declared, touches only
 * what differs, and keeps an order in which no event is given a partition that has no queue.
 */
class EventHubHubChangeTest {

    private static final EntitySpec TWO = new EntitySpec(2, List.of("$Default"));
    private static final String QUEUE_AT = "\\{\"name\":\"([^\"]+)\".*";

    private final ArtemisConfigGenerator generator = new ArtemisConfigGenerator(null);
    private final EventHubNamespaceManager manager =
            new EventHubNamespaceManager(null, null, mock(ContainerLifecycleManager.class), generator, null);

    /** Jolokia as far as the client uses it, answering each operation with {@link #failure} or success. */
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private volatile String failure;
    /** The operation {@link #failure} is the answer to, with its first argument, or null for the first of a request. */
    private volatile String failing;
    private HttpServer jolokia;

    @BeforeEach
    void startJolokia() throws Exception {
        ObjectMapper mapper = CoreJackson.jsonMapper();
        jolokia = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        jolokia.createContext("/", exchange -> {
            String answer = "{}";
            if ("POST".equals(exchange.getRequestMethod())) {
                JsonNode sent = mapper.readTree(exchange.getRequestBody().readAllBytes());
                requests.add(sent);
                answer = IntStream.range(0, sent.size())
                        .mapToObj(i -> !fails(sent.get(i), i) ? "{\"status\":200}"
                                : "{\"status\":500,\"error\":\"" + failure + "\"}")
                        .collect(Collectors.joining(",", "[", "]"));
            }
            byte[] body = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        jolokia.start();
    }

    private boolean fails(JsonNode call, int index) {
        return failure != null && (failing == null ? index == 0 : failing.equals(described(call)));
    }

    /** An operation and its first argument, as {@code destroyQueue hub}. */
    private static String described(JsonNode call) {
        String operation = call.path("operation").asString();
        return operation.substring(0, operation.indexOf('(')) + " " + call.path("arguments").get(0).asString();
    }

    /** The partition plugin's operations the broker was sent, in order. */
    private List<String> partitionCalls() {
        return requests.stream().flatMap(request -> IntStream.range(0, request.size()).mapToObj(request::get))
                .filter(call -> call.path("mbean").asString().endsWith("EventHubPartitions"))
                .map(EventHubHubChangeTest::described).toList();
    }

    /** Runs the namespace {@code ns} with these hubs on the fake broker, and returns the hubs it holds from then on. */
    private Map<String, EntitySpec> running(Map<String, EntitySpec> configured, Map<String, EntitySpec> created) {
        Map<String, EntitySpec> hubs =
                new ConcurrentHashMap<>(EventHubNamespaceManager.withCreated(configured, created));
        manager.registerBroker("ns", management(), configured, hubs);
        return hubs;
    }

    @AfterEach
    void stopJolokia() {
        jolokia.stop(0);
    }

    private ArtemisManagement management() {
        return new ArtemisManagement(URI.create("http://" + jolokia.getAddress().getHostString() + ":"
                + jolokia.getAddress().getPort() + "/console/jolokia"));
    }

    private static List<String> firstArguments(List<Call> calls, String operation) {
        return calls.stream().filter(call -> call.operation().startsWith(operation + "("))
                .map(call -> String.valueOf(call.arguments().getFirst())).toList();
    }

    private static List<String> queueNames(List<Call> calls) {
        return firstArguments(calls, "createQueue").stream().map(json -> json.replaceAll(QUEUE_AT, "$1")).toList();
    }

    @Test
    @DisplayName("creating a hub creates every address, queue and divert broker.xml would declare for it")
    void aNewHubGetsTheObjectsBrokerXmlDeclares() {
        List<Call> calls = manager.hubChange("ns", "hub", null, TWO);
        String xml = generator.generate("ns", Map.of("hub", TWO));

        HubTopology topology = generator.topology("ns", "hub", TWO, List.of());
        assertEquals(topology.addresses(), firstArguments(calls, "createAddress"));
        assertEquals(topology.queues().stream().map(HubTopology.Queue::name).toList(), queueNames(calls));
        assertEquals(topology.diverts().stream().map(HubTopology.Divert::name).toList(),
                firstArguments(calls, "createDivert"));
        topology.addresses().forEach(address ->
                assertTrue(xml.contains("<address name=\"" + address + "\""), address));
        firstArguments(calls, "createDivert").forEach(divert ->
                assertTrue(xml.contains("<divert name=\"" + divert + "\""), divert));
        assertTrue(firstArguments(calls, "createQueue").stream().anyMatch(queue ->
                queue.contains("hub/ConsumerGroups/$Default/Partitions/1") && queue.contains("\"non-destructive\":true")));
    }

    @Test
    @DisplayName("the partition count changes after the new queues and diverts, and old diverts go before their queues")
    void eventsAreNeverGivenAPartitionWithoutAQueue() {
        List<String> growing = operations(manager.hubChange("ns", "hub", TWO, new EntitySpec(3, List.of("$Default"))));
        assertTrue(growing.lastIndexOf("createDivert") < growing.lastIndexOf("configure"), growing.toString());
        assertTrue(growing.lastIndexOf("createQueue") < growing.indexOf("createDivert"), growing.toString());
        assertFalse(growing.contains("destroyQueue"), growing.toString());

        List<String> deleting = operations(manager.hubChange("ns", "hub", TWO, null));
        assertTrue(deleting.lastIndexOf("destroyDivert") < deleting.indexOf("destroyQueue"), deleting.toString());
        assertTrue(deleting.lastIndexOf("destroyQueue") < deleting.indexOf("deleteAddress"), deleting.toString());
    }

    private static List<String> operations(List<Call> calls) {
        return calls.stream().map(call -> call.operation().substring(0, call.operation().indexOf('('))).toList();
    }

    @Test
    @DisplayName("a consumer group added to a hub leaves the queues of the others alone")
    void aConsumerGroupTouchesOnlyItsOwnQueues() {
        EntitySpec with = new EntitySpec(2, List.of("$Default", "app"));

        List<Call> adding = manager.hubChange("ns", "hub", TWO, with);
        assertFalse(queueNames(adding).isEmpty());
        assertTrue(queueNames(adding).stream().allMatch(queue -> queue.contains("app")), queueNames(adding).toString());

        List<Call> removing = manager.hubChange("ns", "hub", with, TWO);
        assertEquals(queueNames(adding), firstArguments(removing, "destroyQueue"));
        // The multicast address of the hub is shared by its consumer groups, so it stays.
        assertFalse(firstArguments(removing, "deleteAddress").contains("ns/hub"));
        assertTrue(firstArguments(removing, "deleteAddress").contains("hub/ConsumerGroups/app/Partitions/0"));
    }

    @Test
    @DisplayName("a new retention changes the retention plugin's setting and no queue")
    void aNewRetentionTouchesNoQueue() {
        List<Call> calls = manager.hubChange("ns", "hub", TWO,
                new EntitySpec(2, List.of("$Default"), Duration.ofHours(5)));
        assertEquals(List.of("configure", "configure"), operations(calls));
        assertTrue(String.valueOf(calls.getFirst().arguments().getFirst())
                .contains("hub/ConsumerGroups/$Default/Partitions/0=18000000"));
    }

    private static final EntitySpec THREE = new EntitySpec(3, List.of("$Default"));

    /** The broker goes on after a failure within a request, so a delete of one request and of several differ. */
    @ParameterizedTest
    @ValueSource(ints = {1, 4, 100})
    @DisplayName("a hub that could not be deleted keeps its sequence numbers")
    void aFailedDeleteDoesNotForgetTheHub(int partitions) {
        EntitySpec spec = new EntitySpec(partitions, List.of("$Default"));
        Map<String, EntitySpec> hubs = running(Map.of(), Map.of("hub", spec));
        failure = "AMQ229000: other";
        failing = "destroyQueue " + generator.topology("ns", "hub", spec, List.of()).queues().getFirst().name();

        assertThrows(IllegalStateException.class, () -> manager.applyHub("ns", "hub", null));

        assertEquals(List.of("configure hub:" + partitions), partitionCalls());
        assertEquals(spec, hubs.get("hub"));

        failure = null;
        requests.clear();
        manager.applyHub("ns", "hub", null);
        assertEquals(List.of("remove hub"), partitionCalls());
        assertEquals(Map.of(), hubs);
    }

    @Test
    @DisplayName("a hub replaces a configured one named in another casing")
    void aHubReplacesTheConfiguredOneInAnyCasing() {
        assertEquals(Map.of("hub", THREE),
                EventHubNamespaceManager.withCreated(Map.of("Hub", TWO), Map.of("hub", THREE)));

        Map<String, EntitySpec> hubs = running(Map.of("Hub", TWO), Map.of());
        manager.applyHub("ns", "hub", THREE);
        assertEquals(Map.of("hub", THREE), hubs);
        assertEquals(List.of("configure hub:3", "remove Hub"), partitionCalls());
    }

    @Test
    @DisplayName("the configured hub stays when the one that replaces it in another casing cannot")
    void aFailedReplacementKeepsTheConfiguredHub() {
        Map<String, EntitySpec> hubs = running(Map.of("Hub", TWO), Map.of());
        failure = "refused";
        failing = "remove Hub";

        assertThrows(IllegalStateException.class, () -> manager.applyHub("ns", "hub", THREE));

        assertEquals(Map.of("Hub", TWO), hubs);
        assertEquals(List.of("configure hub:3", "remove Hub", "configure Hub:2", "remove hub"), partitionCalls());
    }

    @Test
    @DisplayName("the configured hub is back, empty, once the hub that replaced it is deleted")
    void aDeletedHubGivesTheConfiguredOneBack() {
        Map<String, EntitySpec> hubs = running(Map.of("Hub", TWO), Map.of("hub", THREE));
        manager.applyHub("ns", "hub", null);
        assertEquals(Map.of("Hub", TWO), hubs);
        assertEquals(List.of("remove hub", "configure Hub:2"), partitionCalls());

        // Also when the two are alike: the events go with the hub that is deleted.
        requests.clear();
        hubs = running(Map.of("hub", TWO), Map.of("hub", TWO));
        manager.applyHub("ns", "hub", null);
        assertEquals(Map.of("hub", TWO), hubs);
        assertEquals(List.of("remove hub", "configure hub:2"), partitionCalls());
    }

    @Test
    @DisplayName("a deleted hub is put back when the configured one cannot take its place")
    void aHubStaysWhenTheConfiguredOneCannotComeBack() {
        Map<String, EntitySpec> hubs = running(Map.of("Hub", TWO), Map.of("hub", THREE));
        failure = "refused";
        failing = "configure Hub:2";

        assertThrows(IllegalStateException.class, () -> manager.applyHub("ns", "hub", null));

        assertEquals(Map.of("hub", THREE), hubs);
    }

    @Test
    @DisplayName("a change to a namespace whose broker was stopped fails, and one to a mocked namespace does nothing")
    void aHubNeedsARunningBroker() {
        assertThrows(IllegalStateException.class, () -> manager.applyHub("stopped", "hub", TWO));
        manager.registerMockedNamespace("mocked");
        manager.applyHub("mocked", "hub", TWO);
        assertTrue(requests.isEmpty(), requests.toString());
    }

    @Test
    @DisplayName("operations are sent in order, many to a request")
    void callsAreSentInBatches() {
        List<Call> calls = new ArrayList<>();
        for (int i = 0; i < 450; i++) {
            calls.add(new Call("bean", "op(java.lang.String)", List.of("a" + i), null));
        }
        management().execute(calls);

        assertEquals(List.of(200, 200, 50), requests.stream().map(JsonNode::size).toList());
        assertEquals("a200", requests.get(1).get(0).path("arguments").get(0).asString());
    }

    @Test
    @DisplayName("an error the call does not tolerate fails it, one it tolerates does not")
    void aRefusedOperationFails() {
        Call strict = new Call("bean", "op()", List.of(), null);
        Call tolerant = new Call("bean", "op()", List.of(), ArtemisManagement.ALREADY_EXISTS);
        failure = "AMQ229204: Address already exists: hub";

        management().execute(List.of(tolerant));
        IllegalStateException refused =
                assertThrows(IllegalStateException.class, () -> management().execute(List.of(strict)));
        assertTrue(refused.getMessage().contains("AMQ229204"), refused.getMessage());
        failure = "AMQ229000: other";
        assertThrows(IllegalStateException.class, () -> management().execute(List.of(tolerant)));
    }
}
