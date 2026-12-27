package io.floci.az.compat;

import com.azure.messaging.eventhubs.EventData;
import com.azure.messaging.eventhubs.EventHubConsumerClient;
import com.azure.messaging.eventhubs.EventHubProducerClient;
import com.azure.messaging.eventhubs.models.EventPosition;
import com.azure.messaging.eventhubs.models.PartitionEvent;
import com.azure.messaging.eventhubs.models.SendOptions;
import jakarta.jms.Connection;
import jakarta.jms.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Event hubs and consumer groups created through ARM while the namespace's broker runs, used by the Event Hubs SDK as
 * soon as the PUT answers.
 *
 * <p>The ARM namespace has the name of the running default namespace, so it is the one whose ports the tests know. It
 * is not deleted, because that would stop the broker the other tests use.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Event Hubs created through ARM")
class EventHubArmEntitiesTest {

    private static final String NAMESPACE = System.getenv().getOrDefault("FLOCI_AZ_ENDPOINT", "http://localhost:4577")
            + "/subscriptions/17900000-0000-4000-8000-0000000000e1/resourceGroups/eventhub-arm/providers"
            + "/Microsoft.EventHub/namespaces/" + EmulatorConfig.EVENTHUB_NAMESPACE;
    private static final String DEFAULT_GROUP = "$Default";
    private static final Duration RECEIVE_TIMEOUT = Duration.ofSeconds(3);

    private final HttpClient http = HttpClient.newHttpClient();
    private String hub;

    @BeforeAll
    void createNamespace() throws Exception {
        EmulatorConfig.assumeEmulatorRunning();
        EmulatorConfig.ensureEventHubNamespace();
        Assumptions.assumeTrue(!EmulatorConfig.eventHubMocked,
                "Event Hubs is in mocked mode (no Artemis broker), so there is nothing to send to");
        int status = arm("PUT", "",
                "{\"location\": \"eastus\", \"sku\": {\"name\": \"Premium\", \"tier\": \"Premium\", \"capacity\": 1}}");
        assertTrue(status == 200 || status == 201, "the namespace PUT answered " + status);
    }

    @BeforeEach
    void nameHub() {
        hub = "arm-" + UUID.randomUUID().toString().substring(0, 8);
    }

    @AfterEach
    void deleteHub() throws Exception {
        arm("DELETE", "/eventhubs/" + hub, null);
    }

    @Test
    @DisplayName("a new hub has the partitions it was created with and keeps each event in its partition")
    void aNewHubTakesAndDeliversEvents() throws Exception {
        putHub(2);
        try (EventHubProducerClient producer = producer()) {
            assertEquals(List.of("0", "1"), partitionIds(producer));
            send(producer, "0", "zero");
            send(producer, "1", "one");
            send(producer, null, "any-1");
            send(producer, null, "any-2");
        }
        List<String> zero = receive(DEFAULT_GROUP, "0");
        List<String> one = receive(DEFAULT_GROUP, "1");
        assertTrue(zero.contains("zero"), zero.toString());
        assertTrue(one.contains("one"), one.toString());
        // Without a partition the events go round, one to each.
        assertEquals(2, zero.size(), zero.toString());
        assertEquals(2, one.size(), one.toString());
    }

    @Test
    @DisplayName("a consumer group added to a hub gets its events once each, and the hub keeps those it had")
    void aConsumerGroupIsAddedToAHubInUse() throws Exception {
        putHub(1);
        try (EventHubProducerClient producer = producer()) {
            send(producer, "0", "before");
            assertEquals(200, arm("PUT", "/eventhubs/" + hub + "/consumergroups/app", "{}"));
            send(producer, "0", "after");

            assertEquals(List.of("before", "after"), receive(DEFAULT_GROUP, "0"));
            List<String> app = receive("app", "0");
            assertEquals(1, app.stream().filter("after"::equals).count(), app.toString());

            assertEquals(200, arm("DELETE", "/eventhubs/" + hub + "/consumergroups/app", null));
            send(producer, "0", "last");
            assertEquals(List.of("before", "after", "last"), receive(DEFAULT_GROUP, "0"));
        }
    }

    @Test
    @DisplayName("a premium hub gets more partitions and keeps the events of the ones it had")
    void aHubGrows() throws Exception {
        putHub(1);
        try (EventHubProducerClient producer = producer()) {
            send(producer, "0", "before");
        }
        putHub(3);
        try (EventHubProducerClient producer = producer()) {
            assertEquals(List.of("0", "1", "2"), partitionIds(producer));
            send(producer, "2", "third");
        }
        assertEquals(List.of("before"), receive(DEFAULT_GROUP, "0"));
        assertEquals(List.of("third"), receive(DEFAULT_GROUP, "2"));
    }

    @Test
    @DisplayName("a hub deleted and created again holds none of the events it had")
    void aHubCreatedAgainIsEmpty() throws Exception {
        putHub(1);
        try (EventHubProducerClient producer = producer()) {
            send(producer, "0", "old");
        }
        assertEquals(200, arm("DELETE", "/eventhubs/" + hub, null));
        try (EventHubProducerClient producer = producer()) {
            assertThrows(RuntimeException.class, producer::getEventHubProperties);
        }
        putHub(1);
        try (EventHubProducerClient producer = producer()) {
            assertEquals(List.of("0"), partitionIds(producer));
            send(producer, "0", "new");
        }
        assertEquals(List.of("new"), receive(DEFAULT_GROUP, "0"));
    }

    @Test
    @DisplayName("a hub whose address a client used before it was created works like any other")
    void aHubCreatedAfterAClientNamedIt() throws Exception {
        try (Connection connection = EmulatorConfig.buildAmqpConnectionFactory().createConnection();
             Session session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
            session.createProducer(session.createTopic(hub)).send(session.createTextMessage("too early"));
            putHub(1);
            try (EventHubProducerClient producer = producer()) {
                send(producer, null, "in time");
            }
        }
        assertEquals(List.of("in time"), receive(DEFAULT_GROUP, "0"));
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private void putHub(int partitions) throws Exception {
        assertEquals(200, arm("PUT", "/eventhubs/" + hub,
                "{\"properties\": {\"partitionCount\": " + partitions + ", \"messageRetentionInDays\": 1}}"));
    }

    private int arm(String method, String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(NAMESPACE + path + "?api-version=2024-01-01"))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofMinutes(2))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private EventHubProducerClient producer() {
        return EmulatorConfig.eventHubClientBuilder(hub).buildProducerClient();
    }

    private static List<String> partitionIds(EventHubProducerClient producer) {
        List<String> ids = new ArrayList<>();
        producer.getPartitionIds().forEach(ids::add);
        return ids;
    }

    private static void send(EventHubProducerClient producer, String partition, String body) {
        SendOptions options = new SendOptions();
        if (partition != null) {
            options.setPartitionId(partition);
        }
        producer.send(List.of(new EventData(body)), options);
    }

    private List<String> receive(String consumerGroup, String partition) {
        try (EventHubConsumerClient consumer = EmulatorConfig.eventHubClientBuilder(hub).consumerGroup(consumerGroup)
                .buildConsumerClient()) {
            List<String> bodies = new ArrayList<>();
            for (PartitionEvent event : consumer.receiveFromPartition(partition, 10, EventPosition.earliest(),
                    RECEIVE_TIMEOUT)) {
                bodies.add(event.getData().getBodyAsString());
            }
            return bodies;
        }
    }
}
