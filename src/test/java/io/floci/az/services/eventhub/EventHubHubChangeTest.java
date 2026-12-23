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
                        .mapToObj(i -> failure == null || i > 0 ? "{\"status\":200}"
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
    @DisplayName("the partition count changes after the new queues and diverts, and before the old ones go")
    void eventsAreNeverGivenAPartitionWithoutAQueue() {
        List<String> growing = operations(manager.hubChange("ns", "hub", TWO, new EntitySpec(3, List.of("$Default"))));
        assertTrue(growing.lastIndexOf("createDivert") < growing.lastIndexOf("configure"), growing.toString());
        assertTrue(growing.lastIndexOf("createQueue") < growing.indexOf("createDivert"), growing.toString());
        assertFalse(growing.contains("destroyQueue"), growing.toString());

        List<String> deleting = operations(manager.hubChange("ns", "hub", TWO, null));
        assertTrue(deleting.indexOf("remove") < deleting.indexOf("destroyDivert"), deleting.toString());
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
