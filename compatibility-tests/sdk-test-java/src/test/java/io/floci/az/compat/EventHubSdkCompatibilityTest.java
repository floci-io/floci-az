package io.floci.az.compat;

import com.azure.messaging.eventhubs.EventData;
import com.azure.messaging.eventhubs.EventDataBatch;
import com.azure.messaging.eventhubs.EventHubConsumerClient;
import com.azure.messaging.eventhubs.EventHubProducerClient;
import com.azure.messaging.eventhubs.EventHubProperties;
import com.azure.messaging.eventhubs.models.CreateBatchOptions;
import com.azure.messaging.eventhubs.models.EventPosition;
import com.azure.messaging.eventhubs.models.PartitionEvent;
import jakarta.jms.Connection;
import jakarta.jms.JMSException;
import jakarta.jms.MessageProducer;
import jakarta.jms.Session;
import jakarta.jms.TextMessage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Event Hubs compatibility tests driven by the Azure Event Hubs SDK.
 *
 * The sibling {@link EventHubCompatibilityTest} speaks raw AMQP through JMS, which reaches the
 * broker without ever asking it for anything Event Hubs specific. This one goes through the SDK a
 * real application uses, so it covers what only the SDK asks for: the hub's partition list over
 * {@code $management}, a send fanned out across those partitions, and a receiver that names where
 * in the stream to start.
 *
 * The start position is the part worth stating plainly: the SDK expresses every one of them —
 * "earliest" included — as an AMQP selector over a message annotation, so a receiver that cannot
 * have its start position honoured cannot attach at all.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.DisplayName.class)
@DisplayName("Event Hubs SDK Compatibility")
class EventHubSdkCompatibilityTest {

    private static final String CONSUMER_GROUP = "$Default";
    private static final Duration RECEIVE_TIMEOUT = Duration.ofSeconds(3);
    private static final int EVENT_COUNT = 8;
    /** How many events one read takes off a partition. Comfortably more than this test sends. */
    private static final int RECEIVE_LIMIT = EVENT_COUNT * 4;
    /** The pause between two sends whose events must not share an enqueued time. */
    private static final long SEND_PAUSE_MS = 5;
    /** Producers that send to one partition at the same time, each over a connection of its own. */
    private static final int CONCURRENT_PRODUCERS = 4;
    /** The events each of them sends, one event per send, so that their sends overlap often. */
    private static final int EVENTS_PER_PRODUCER = 25;
    private static final long CONCURRENT_SENDS_TIMEOUT_SECONDS = 60;
    /** The annotations Azure sets on every event it delivers, which the SDK reads the position from. */
    private static final Set<String> POSITION_ANNOTATIONS =
            Set.of("x-opt-sequence-number", "x-opt-offset", "x-opt-enqueued-time");

    private EventHubProducerClient producer;
    private String testId;
    /**
     * Where a test reads its own events back from. A read removes no event, so every earlier test's
     * events stay in the partitions until the hub's retention ends, and a read from the earliest
     * event would fill up with them before it reached this test's. A second before the test starts
     * leaves room for the clocks of the test and the broker to differ a little; the events of that
     * second are too few to fill a read.
     */
    private EventPosition testStart;

    @BeforeAll
    void setup() throws Exception {
        EmulatorConfig.assumeEmulatorRunning();
        EmulatorConfig.ensureEventHubNamespace();
        Assumptions.assumeTrue(!EmulatorConfig.eventHubMocked,
                "Event Hubs is in mocked mode (no Artemis broker) — SDK tests skipped");
        producer = EmulatorConfig.eventHubClientBuilder().buildProducerClient();
    }

    @AfterAll
    void teardown() {
        if (producer != null) {
            producer.close();
        }
    }

    @BeforeEach
    void newTestId() {
        testId = UUID.randomUUID().toString().replace("-", "");
        testStart = EventPosition.fromEnqueuedTime(Instant.now().minusSeconds(1));
    }

    @Test
    @DisplayName("01. Hub properties list the configured partitions")
    void hubPropertiesListPartitions() {
        EventHubProperties properties = producer.getEventHubProperties();

        assertEquals(EmulatorConfig.EVENTHUB_NAME, properties.getName());
        List<String> partitionIds = new ArrayList<>();
        properties.getPartitionIds().forEach(partitionIds::add);
        assertFalse(partitionIds.isEmpty(), "the hub reported no partitions");
        assertEquals(partitionIds.size(), new HashSet<>(partitionIds).size(),
                "partition ids are not distinct: " + partitionIds);
    }

    @Test
    @DisplayName("02. Events sent without a key spread over the partitions")
    void eventsSpreadOverPartitions() {
        List<String> partitionIds = partitionIds();
        Assumptions.assumeTrue(partitionIds.size() > 1,
                "the hub has one partition — nothing to spread over");

        send(EVENT_COUNT);

        Set<String> partitionsUsed = new HashSet<>();
        int received = 0;
        for (String partitionId : partitionIds) {
            List<String> bodies = receiveFrom(partitionId, testStart);
            received += bodies.size();
            if (!bodies.isEmpty()) {
                partitionsUsed.add(partitionId);
            }
        }

        assertEquals(EVENT_COUNT, received, "not every event was received back");
        assertTrue(partitionsUsed.size() > 1,
                "every event landed in one partition: " + partitionsUsed);
    }

    @Test
    @DisplayName("03. A partition key keeps its events together")
    void partitionKeyKeepsEventsTogether() {
        String key = "key-" + testId;
        try (EventHubProducerClient keyed = EmulatorConfig.eventHubClientBuilder().buildProducerClient()) {
            var batch = keyed.createBatch(new CreateBatchOptions().setPartitionKey(key));
            for (int i = 0; i < EVENT_COUNT; i++) {
                assertTrue(batch.tryAdd(event(i)), "the batch would not take event " + i);
            }
            keyed.send(batch);
        }

        Set<String> partitionsUsed = new HashSet<>();
        int received = 0;
        for (String partitionId : partitionIds()) {
            List<String> bodies = receiveFrom(partitionId, testStart);
            received += bodies.size();
            if (!bodies.isEmpty()) {
                partitionsUsed.add(partitionId);
            }
        }

        assertEquals(EVENT_COUNT, received, "not every event was received back");
        assertEquals(1, partitionsUsed.size(),
                "one partition key was spread over several partitions: " + partitionsUsed);
    }

    /**
     * The SDK addresses a pinned partition as {@code {hub}/Partitions/{id}} rather than annotating
     * the message, so this covers a send that never reaches the partition-choosing code at all.
     * Without a sender address at that path the send is acked against an auto-created address and
     * the events are gone.
     */
    @Test
    @DisplayName("04. Events sent to a named partition arrive on that partition")
    void explicitPartitionSendsArriveOnThatPartition() {
        List<String> partitionIds = partitionIds();
        String target = partitionIds.get(partitionIds.size() - 1);

        try (EventHubProducerClient pinned = EmulatorConfig.eventHubClientBuilder().buildProducerClient()) {
            var batch = pinned.createBatch(new CreateBatchOptions().setPartitionId(target));
            for (int i = 0; i < EVENT_COUNT; i++) {
                assertTrue(batch.tryAdd(event(i)), "the batch would not take event " + i);
            }
            pinned.send(batch);
        }

        for (String partitionId : partitionIds) {
            List<String> bodies = receiveFrom(partitionId, testStart);
            if (partitionId.equals(target)) {
                assertEquals(EVENT_COUNT, bodies.size(),
                        "partition " + target + " did not receive the events addressed to it");
            } else {
                assertEquals(List.of(), bodies,
                        "partition " + partitionId + " received events addressed to " + target);
            }
        }
    }

    @Test
    @DisplayName("05. A receiver started at the latest position skips what came before")
    void latestPositionSkipsEarlierEvents() {
        List<String> partitionIds = partitionIds();
        send(EVENT_COUNT);

        int received = 0;
        for (String partitionId : partitionIds) {
            received += receiveFrom(partitionId, EventPosition.latest()).size();
        }

        assertEquals(0, received, "a receiver at the latest position replayed earlier events");
    }

    /**
     * A producer and a consumer that spell the hub's address differently still meet.
     *
     * The SDK names the entity alone; the Python and Rust SDKs name it under
     * {@code {scheme}://{host}/}. Both are the same hub, so both have to reach the same partition
     * queues. They did not while the topology was generated once per spelling: each spelling had
     * its own private set of queues, and every one-SDK test passed because it used the same
     * spelling at both ends. Qpid JMS stands in for the other SDKs here — what matters is the
     * address on the wire, not which client library wrote it.
     */
    @Test
    @DisplayName("06. A producer addressing the hub by URI reaches the same partitions")
    void uriAddressedSendsReachTheSamePartitions() throws JMSException {
        String uriForm = "amqps://" + EmulatorConfig.eventHubFullyQualifiedNamespace()
                + "/" + EmulatorConfig.EVENTHUB_NAME;

        try (Connection conn = EmulatorConfig.buildAmqpConnectionFactory().createConnection();
             Session session = conn.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
            conn.start();
            MessageProducer producer = session.createProducer(session.createQueue(uriForm));
            for (int i = 0; i < EVENT_COUNT; i++) {
                TextMessage msg = session.createTextMessage("event-" + i);
                msg.setStringProperty("testId", testId);
                producer.send(msg);
            }
        }

        int received = 0;
        for (String partitionId : partitionIds()) {
            received += receiveFrom(partitionId, testStart).size();
        }
        assertEquals(EVENT_COUNT, received,
                "events sent to " + uriForm + " did not reach the partitions the SDK reads");
    }

    /**
     * The broker keeps each event's partition and stream position for its own diverts and
     * selectors. Azure sends neither as an application property, only the position, as
     * annotations, so that is all a client may receive.
     */
    @Test
    @DisplayName("07. An event carries its position as Azure sends it, and no floci property")
    void eventsCarryTheirPositionAsAzureSendsIt() {
        String partitionId = partitionIds().get(0);
        Instant sentFrom = Instant.now();
        sendTo(partitionId, 0, EVENT_COUNT);

        List<EventData> events = receiveEvents(partitionId, testStart);

        assertEquals(EVENT_COUNT, events.size(), "not every event was received back");
        long previous = -1;
        for (EventData event : events) {
            List<String> internal = event.getProperties().keySet().stream()
                    .filter(key -> key.startsWith("floci_")).toList();
            assertEquals(List.of(), internal, "the event carries properties Azure never sends");
            Map<String, Object> annotations = event.getRawAmqpMessage().getMessageAnnotations();
            assertTrue(annotations.keySet().containsAll(POSITION_ANNOTATIONS),
                    "the event lacks a position annotation: " + annotations.keySet());
            long sequence = event.getSequenceNumber();
            assertTrue(sequence > previous, "sequence numbers do not increase: " + previous + ", " + sequence);
            assertEquals(Long.toString(sequence), event.getOffsetString());
            assertFalse(event.getEnqueuedTime().isBefore(sentFrom.minusSeconds(1)),
                    "enqueued before it was sent: " + event.getEnqueuedTime());
            assertFalse(event.getEnqueuedTime().isAfter(Instant.now()),
                    "enqueued in the future: " + event.getEnqueuedTime());
            previous = sequence;
        }
    }

    @Test
    @DisplayName("08. A receiver started at a sequence number reads from that event on")
    void sequenceNumberPositionReadsFromThere() {
        String partitionId = partitionIds().get(0);
        sendTo(partitionId, 0, EVENT_COUNT);
        List<EventData> events = receiveEvents(partitionId, testStart);
        long middle = events.get(EVENT_COUNT / 2).getSequenceNumber();

        assertReadsFrom(partitionId, EventPosition.fromSequenceNumber(middle, true), events,
                event -> event.getSequenceNumber() >= middle);
    }

    @Test
    @DisplayName("09. A receiver started at an offset reads the events after it")
    void offsetPositionReadsFromThere() {
        String partitionId = partitionIds().get(0);
        sendTo(partitionId, 0, EVENT_COUNT);
        List<EventData> events = receiveEvents(partitionId, testStart);
        long middle = Long.parseLong(events.get(EVENT_COUNT / 2).getOffsetString());

        EventPosition position = EventPosition.fromOffsetString(Long.toString(middle));

        assertReadsFrom(partitionId, position, events, event -> position.isInclusive()
                ? Long.parseLong(event.getOffsetString()) >= middle
                : Long.parseLong(event.getOffsetString()) > middle);
    }

    @Test
    @DisplayName("10. A receiver started at an enqueued time reads the events after it")
    void enqueuedTimePositionReadsFromThere() throws InterruptedException {
        String partitionId = partitionIds().get(0);
        // One event per send, some milliseconds apart: the enqueued time has millisecond
        // resolution, and events that share one cannot tell whether the position is honoured.
        for (int i = 0; i < EVENT_COUNT; i++) {
            sendTo(partitionId, i, 1);
            Thread.sleep(SEND_PAUSE_MS);
        }
        List<EventData> events = receiveEvents(partitionId, testStart);
        Instant middle = events.get(EVENT_COUNT / 2).getEnqueuedTime();

        EventPosition position = EventPosition.fromEnqueuedTime(middle);

        assertReadsFrom(partitionId, position, events, event -> position.isInclusive()
                ? !event.getEnqueuedTime().isBefore(middle)
                : event.getEnqueuedTime().isAfter(middle));
    }

    /**
     * Event Hubs numbers the events of a partition in the order they enter it, so a reader receives
     * them with increasing sequence numbers. Sends that overlap are where this can go wrong: an
     * event can get its number before an event with a lower number has entered the partition. The
     * reader then sees the sequence number go back, and a consumer that resumes from its last
     * checkpoint reads events again.
     *
     * <p>Every second producer marks its events durable. The broker stores a durable event before
     * it adds the event to the partition, so that path has to keep the order too.
     */
    @Test
    @DisplayName("11. Events sent at the same time over several connections arrive in sequence order")
    void overlappingSendsArriveInSequenceOrder() throws Exception {
        String partitionId = partitionIds().get(0);
        int eventCount = CONCURRENT_PRODUCERS * EVENTS_PER_PRODUCER;
        List<EventHubProducerClient> producers = new ArrayList<>();
        ExecutorService senders = Executors.newFixedThreadPool(CONCURRENT_PRODUCERS);
        try {
            for (int p = 0; p < CONCURRENT_PRODUCERS; p++) {
                EventHubProducerClient sender = EmulatorConfig.eventHubClientBuilder().buildProducerClient();
                producers.add(sender);
                // Opens the connection, so that the sends below start at the same time.
                sender.getPartitionIds();
            }
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Void>> sends = new ArrayList<>();
            for (int p = 0; p < CONCURRENT_PRODUCERS; p++) {
                EventHubProducerClient sender = producers.get(p);
                int first = p * EVENTS_PER_PRODUCER;
                boolean durable = p % 2 == 1;
                sends.add(senders.submit(() -> {
                    start.await();
                    for (int i = first; i < first + EVENTS_PER_PRODUCER; i++) {
                        EventData event = event(i);
                        event.getRawAmqpMessage().getHeader().setDurable(durable);
                        EventDataBatch batch =
                                sender.createBatch(new CreateBatchOptions().setPartitionId(partitionId));
                        assertTrue(batch.tryAdd(event), "the batch would not take event " + i);
                        sender.send(batch);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<Void> send : sends) {
                send.get(CONCURRENT_SENDS_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            }
        } finally {
            senders.shutdownNow();
            producers.forEach(EventHubProducerClient::close);
        }

        List<EventData> events = receiveEvents(partitionId, testStart, eventCount * 2);

        assertEquals(eventCount, events.size(), "not every event was received back");
        long previous = -1;
        for (EventData event : events) {
            long sequence = event.getSequenceNumber();
            assertTrue(sequence > previous,
                    "event " + sequence + " arrived after event " + previous + " in partition " + partitionId);
            previous = sequence;
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private List<String> partitionIds() {
        List<String> partitionIds = new ArrayList<>();
        producer.getPartitionIds().forEach(partitionIds::add);
        return partitionIds;
    }

    private EventData event(int index) {
        EventData event = new EventData("event-" + index);
        event.getProperties().put("testId", testId);
        return event;
    }

    private void send(int count) {
        for (int i = 0; i < count; i++) {
            var batch = producer.createBatch();
            assertTrue(batch.tryAdd(event(i)), "the batch would not take event " + i);
            producer.send(batch);
        }
    }

    /** Sends events {@code first} to {@code first + count - 1} to one partition, in one batch. */
    private void sendTo(String partitionId, int first, int count) {
        EventDataBatch batch = producer.createBatch(new CreateBatchOptions().setPartitionId(partitionId));
        for (int i = first; i < first + count; i++) {
            assertTrue(batch.tryAdd(event(i)), "the batch would not take event " + i);
        }
        producer.send(batch);
    }

    /**
     * A receiver at {@code position} reads exactly the events {@code fromPosition} keeps, and those
     * are some of the events but not all, so the read shows that the earlier ones are skipped.
     */
    private void assertReadsFrom(String partitionId, EventPosition position, List<EventData> events,
                                 Predicate<EventData> fromPosition) {
        List<String> expected = bodies(events, fromPosition);
        assertFalse(expected.isEmpty(), position + " selects none of the events");
        assertTrue(expected.size() < events.size(), position + " selects every event");
        assertEquals(expected, receiveFrom(partitionId, position));
    }

    /** This test's own events on one partition, from {@code position} onwards, in order. */
    private List<EventData> receiveEvents(String partitionId, EventPosition position) {
        return receiveEvents(partitionId, position, RECEIVE_LIMIT);
    }

    /** As above, for a test that sends more events than {@link #RECEIVE_LIMIT}. */
    private List<EventData> receiveEvents(String partitionId, EventPosition position, int limit) {
        List<EventData> events = new ArrayList<>();
        try (EventHubConsumerClient consumer =
                     EmulatorConfig.eventHubClientBuilder()
                             .consumerGroup(CONSUMER_GROUP)
                             .buildConsumerClient()) {
            for (PartitionEvent event :
                    consumer.receiveFromPartition(partitionId, limit, position, RECEIVE_TIMEOUT)) {
                if (testId.equals(event.getData().getProperties().get("testId"))) {
                    events.add(event.getData());
                }
            }
        }
        return events;
    }

    private static List<String> bodies(List<EventData> events, Predicate<EventData> keep) {
        return events.stream().filter(keep).map(EventData::getBodyAsString).toList();
    }

    /** Bodies of this test's own events on one partition, from {@code position} onwards. */
    private List<String> receiveFrom(String partitionId, EventPosition position) {
        return bodies(receiveEvents(partitionId, position), event -> true);
    }
}
