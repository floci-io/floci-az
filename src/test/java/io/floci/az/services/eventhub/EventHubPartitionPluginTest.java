package io.floci.az.services.eventhub;

import org.apache.activemq.artemis.api.core.SimpleString;
import org.apache.activemq.artemis.core.filter.impl.FilterImpl;
import org.apache.activemq.artemis.core.io.IOCallback;
import org.apache.activemq.artemis.core.persistence.StorageManager;
import org.apache.activemq.artemis.core.postoffice.RoutingStatus;
import org.apache.activemq.artemis.core.server.ActiveMQServer;
import org.apache.activemq.artemis.core.server.ServerSession;
import org.apache.activemq.artemis.core.server.plugin.ActiveMQServerPlugin;
import org.apache.activemq.artemis.protocol.amqp.broker.AMQPMessage;
import org.apache.activemq.artemis.protocol.amqp.broker.AMQPStandardMessage;
import org.apache.activemq.artemis.protocol.amqp.exceptions.ActiveMQAMQPException;
import org.apache.activemq.artemis.utils.collections.TypedProperties;
import org.apache.qpid.proton.Proton;
import org.apache.qpid.proton.amqp.Symbol;
import org.apache.qpid.proton.amqp.messaging.ApplicationProperties;
import org.apache.qpid.proton.amqp.messaging.MessageAnnotations;
import org.apache.qpid.proton.codec.ReadableBuffer;
import org.apache.qpid.proton.message.Message;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.time.Duration;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The partition plugin stamps each event with its partition and its position in the partition's
 * stream. The partition diverts and the start-position selectors filter on those values, so the
 * broker keeps them; Azure sends none of them as application properties, so the client receives
 * them only as the {@code x-opt-*} annotations Azure sends.
 *
 * <p>Only events get them: the same broker routes the CBS and management requests and replies, and
 * those must reach their receiver with no partition stamp, as Azure sends them.
 *
 * <p>A partition's events enter it in the order of their sequence numbers. The broker can add an
 * event to the partition queues after its send has returned, once the journal has stored it, so the
 * plugin holds the partition's turn until then. The tests call the plugin as the broker does:
 * {@code beforeSend}, then {@code afterSend} on the same thread. A send that does not get its turn
 * in time fails with {@code com.microsoft:server-busy}, which the client retries.
 */
class EventHubPartitionPluginTest {

    private static final Set<String> STAMPS =
            Set.of("floci_partition", "floci_offset", "floci_sequence_number", "floci_enqueued_time");
    /** How long a send that has to wait is watched to see that it does. */
    private static final long WAITING_MS = 500;
    /** How long a send that does not have to wait may take, on a slow machine. */
    private static final long DONE_MS = 10_000;
    /** The wait for a turn of a plugin whose sends give up early. */
    private static final Duration SHORT_TURN_TIMEOUT = Duration.ofMillis(200);
    private static final String SERVER_BUSY = "com.microsoft:server-busy";

    private static URLClassLoader loader;
    private static ActiveMQServerPlugin plugin;

    @BeforeAll
    static void loadPlugin() throws Exception {
        URL jar = EventHubPartitionPluginTest.class.getResource(EventHubNamespaceManager.ARTEMIS_EXTENSION_RESOURCE);
        assertNotNull(jar, "Jar not found: " + EventHubNamespaceManager.ARTEMIS_EXTENSION_RESOURCE
                + "; the build writes it, so run the build");
        loader = new URLClassLoader(new URL[]{jar}, EventHubPartitionPluginTest.class.getClassLoader());
        plugin = newPlugin(IOCallback::done);
    }

    /**
     * A plugin on a broker whose storage manager hands each completion callback to
     * {@code afterCompleteOperations}: running it at once is a session with nothing pending, keeping
     * it is a session still waiting for the journal.
     */
    private static ActiveMQServerPlugin newPlugin(Consumer<IOCallback> afterCompleteOperations) throws Exception {
        return newPlugin(afterCompleteOperations, (ActiveMQServerPlugin)
                Class.forName("io.floci.az.artemis.EventHubPartitionPlugin", true, loader)
                        .getDeclaredConstructor().newInstance());
    }

    /** As {@link #newPlugin(Consumer)}, with sends that wait at most {@code turnTimeout} for their turn. */
    private static ActiveMQServerPlugin newPlugin(Consumer<IOCallback> afterCompleteOperations, Duration turnTimeout)
            throws Exception {
        Constructor<?> constructor = Class.forName("io.floci.az.artemis.EventHubPartitionPlugin", true, loader)
                .getDeclaredConstructor(Duration.class);
        constructor.setAccessible(true);
        return newPlugin(afterCompleteOperations, (ActiveMQServerPlugin) constructor.newInstance(turnTimeout));
    }

    private static ActiveMQServerPlugin newPlugin(Consumer<IOCallback> afterCompleteOperations,
                                                  ActiveMQServerPlugin created) {
        created.init(Map.of("entities", "eh1:4,eh2:1"));
        StorageManager storage = mock(StorageManager.class);
        doAnswer(invocation -> {
            afterCompleteOperations.accept(invocation.getArgument(0));
            return null;
        }).when(storage).afterCompleteOperations(any(IOCallback.class));
        ActiveMQServer server = mock(ActiveMQServer.class);
        when(server.getStorageManager()).thenReturn(storage);
        created.registered(server);
        return created;
    }

    @AfterAll
    static void close() throws Exception {
        loader.close();
    }

    /** Every form a producer addresses a hub by, the namespace-carrying ones included. */
    @ParameterizedTest
    @ValueSource(strings = {"eh1", "eh1/Partitions/2", "eh2", "emulatorNs1/eh1", "amqp://localhost/emulatorNs1/eh1"})
    @DisplayName("an event to a hub gets its partition and its stream position")
    void stampsEvents(String address) throws Exception {
        AMQPMessage event = send(address, Map.of("probe", "event"));

        assertEquals(Map.of("probe", "event"), applicationProperties(event));
        assertEquals(Set.of("x-opt-partition-id", "x-opt-offset", "x-opt-sequence-number", "x-opt-enqueued-time"),
                annotations(event).keySet());
        assertEquals(STAMPS, flociBrokerProperties(event));
    }

    /**
     * The CBS and management nodes and their intercept addresses, a Service Bus style entity
     * management node, and an address that names no hub at all.
     */
    @ParameterizedTest
    @ValueSource(strings = {"$cbs", "$management", "$cbs-intercept", "$management-intercept", "eh1/$management", "eh9"})
    @DisplayName("a message to any other address gets no partition stamp")
    void leavesEverythingElseAlone(String address) throws Exception {
        AMQPMessage reply = send(address, Map.of("status-code", 202, "status-description", "Accepted"));

        assertEquals(Map.of("status-code", 202, "status-description", "Accepted"), applicationProperties(reply));
        assertEquals(Map.of(), annotations(reply));
        assertEquals(Set.of(), flociBrokerProperties(reply));
    }

    @Test
    @DisplayName("an event reaches the client with its stream position as annotations and no floci property")
    void keepsTheStampsOffTheWire() throws Exception {
        long sentAt = System.currentTimeMillis();

        AMQPMessage event = send("eh1/Partitions/2", Map.of("testId", "abc"));

        assertEquals(Map.of("testId", "abc"), applicationProperties(event));
        Map<String, Object> annotations = annotations(event);
        long sequence = (Long) annotations.get("x-opt-sequence-number");
        assertEquals("2", annotations.get("x-opt-partition-id"));
        assertEquals(Long.toString(sequence), annotations.get("x-opt-offset"));
        Date enqueuedTime = assertInstanceOf(Date.class, annotations.get("x-opt-enqueued-time"));
        assertTrue(enqueuedTime.getTime() >= sentAt, "enqueued before it was sent: " + enqueuedTime);

        assertEquals("2", brokerProperty(event, "floci_partition"));
        assertEquals(sequence, brokerProperty(event, "floci_offset"));
        assertEquals(sequence, brokerProperty(event, "floci_sequence_number"));
        assertEquals(enqueuedTime.getTime(), brokerProperty(event, "floci_enqueued_time"));
    }

    /**
     * A selector reads the application properties first. A client property of the same name would
     * otherwise steer the event to a partition the plugin did not choose.
     */
    @Test
    @DisplayName("a client property named like a stamp is dropped, so the broker's value decides")
    void dropsAClientPropertyOfTheSameName() throws Exception {
        AMQPMessage event = send("eh1/Partitions/1", Map.of("testId", "abc", "floci_partition", "3"));

        assertEquals(Map.of("testId", "abc"), applicationProperties(event));
        assertTrue(FilterImpl.createFilter("floci_partition = '1'").match(event));
        assertFalse(FilterImpl.createFilter("floci_partition = '3'").match(event));
    }

    /**
     * Two sends to one partition overlap. The first event is durable and still waits for the
     * journal when its send returns, so it is not in the partition yet. The second send must not
     * take a number before it is: its event could enter the partition first.
     */
    @Test
    @DisplayName("a send to a partition waits until the event before it is in the partition")
    void aSendWaitsUntilTheEventBeforeItIsInThePartition() throws Exception {
        List<IOCallback> pending = new CopyOnWriteArrayList<>();
        ActiveMQServerPlugin ordered = newPlugin(pending::add);
        ExecutorService otherConnection = Executors.newSingleThreadExecutor();
        try {
            AMQPMessage first = send(ordered, "eh1/Partitions/0");
            Future<AMQPMessage> second = otherConnection.submit(() -> send(ordered, "eh1/Partitions/0"));

            assertThrows(TimeoutException.class, () -> second.get(WAITING_MS, TimeUnit.MILLISECONDS),
                    "the second send took a number before the first event was in the partition");
            pending.forEach(IOCallback::done);

            assertEquals(sequenceNumber(first) + 1, sequenceNumber(second.get(DONE_MS, TimeUnit.MILLISECONDS)));
        } finally {
            otherConnection.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"eh1/Partitions/1", "eh1/Partitions/3", "eh2"})
    @DisplayName("a send to another partition does not wait for the turn of a partition")
    void aSendToAnotherPartitionDoesNotWait(String address) throws Exception {
        ActiveMQServerPlugin ordered = newPlugin(callback -> { });
        ExecutorService otherConnection = Executors.newSingleThreadExecutor();
        try {
            send(ordered, "eh1/Partitions/0");

            Future<AMQPMessage> elsewhere = otherConnection.submit(() -> send(ordered, address));

            assertEquals(0L, sequenceNumber(elsewhere.get(DONE_MS, TimeUnit.MILLISECONDS)));
        } finally {
            otherConnection.shutdownNow();
        }
    }

    @Test
    @DisplayName("a send that fails gives the partition's turn back at once")
    void aFailedSendGivesTheTurnBack() throws Exception {
        ActiveMQServerPlugin ordered = newPlugin(callback -> { });
        ExecutorService otherConnection = Executors.newSingleThreadExecutor();
        try {
            AMQPStandardMessage failed = message("eh1/Partitions/0", Map.of());
            ordered.beforeSend(mock(ServerSession.class), null, failed, false, false);
            ordered.onSendException(mock(ServerSession.class), null, failed, false, false,
                    new IllegalStateException("routing failed"));

            Future<AMQPMessage> next = otherConnection.submit(() -> send(ordered, "eh1/Partitions/0"));

            assertEquals(sequenceNumber(failed) + 1, sequenceNumber(next.get(DONE_MS, TimeUnit.MILLISECONDS)));
        } finally {
            otherConnection.shutdownNow();
        }
    }

    /**
     * The event before is still not in the partition when the next send's wait ends. That send fails
     * as busy, so the client retries it, and takes no number: the retry gets the next number in
     * order.
     */
    @Test
    @DisplayName("a send that does not get the partition's turn in time fails as busy and takes no number")
    void aSendThatDoesNotGetItsTurnFails() throws Exception {
        List<IOCallback> pending = new CopyOnWriteArrayList<>();
        ActiveMQServerPlugin ordered = newPlugin(pending::add, SHORT_TURN_TIMEOUT);
        ExecutorService otherConnection = Executors.newSingleThreadExecutor();
        try {
            AMQPMessage first = send(ordered, "eh1/Partitions/0");
            AMQPStandardMessage busy = message("eh1/Partitions/0", Map.of());

            Future<?> refused = otherConnection.submit(() -> {
                ordered.beforeSend(mock(ServerSession.class), null, busy, false, false);
                return null;
            });

            assertServerBusy(assertThrows(ExecutionException.class, () -> refused.get(DONE_MS, TimeUnit.MILLISECONDS))
                    .getCause());
            assertNull(annotations(busy).get("x-opt-sequence-number"), "the refused send took a number");
            pending.forEach(IOCallback::done);
            Future<AMQPMessage> retry = otherConnection.submit(() -> send(ordered, "eh1/Partitions/0"));
            assertEquals(sequenceNumber(first) + 1, sequenceNumber(retry.get(DONE_MS, TimeUnit.MILLISECONDS)));
        } finally {
            otherConnection.shutdownNow();
        }
    }

    @Test
    @DisplayName("a hub configured while the broker runs gets its partitions, and one removed starts its streams again")
    void hubsChangeWhileTheBrokerRuns() throws Exception {
        ActiveMQServerPlugin running = newPlugin(IOCallback::done);
        change(running, "configure", "late:3");
        Set<Object> partitions = Set.of(stampedPartition(running), stampedPartition(running), stampedPartition(running));
        assertEquals(Set.of("0", "1", "2"), partitions);
        long first = sequenceNumber(send(running, "late/Partitions/0"));
        assertEquals(first + 1, sequenceNumber(send(running, "late/Partitions/0")));

        change(running, "remove", "late");
        change(running, "configure", "late:1");
        assertEquals(0, sequenceNumber(send(running, "late/Partitions/0")));
    }

    /**
     * The hub is removed while one send holds the partition's turn and another waits for it. The hub created again
     * starts at 0, so no event with a number of the old one may enter it.
     */
    @Test
    @DisplayName("removing a hub waits for the send in progress, and a send that waited starts in the new hub's stream")
    void aRemovedHubsNumbersAreNotUsedAgain() throws Exception {
        List<IOCallback> pending = new CopyOnWriteArrayList<>();
        ActiveMQServerPlugin running = newPlugin(pending::add);
        AMQPMessage first = send(running, "eh2");
        AtomicReference<AMQPMessage> waited = new AtomicReference<>();
        Thread sender = new Thread(() -> {
            try {
                waited.set(send(running, "eh2"));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        ExecutorService management = Executors.newSingleThreadExecutor();
        try {
            sender.start();
            awaitWaiting(sender);

            Future<?> replaced = management.submit(() -> {
                change(running, "remove", "eh2");
                change(running, "configure", "eh2:1");
                return null;
            });
            assertThrows(TimeoutException.class, () -> replaced.get(WAITING_MS, TimeUnit.MILLISECONDS),
                    "the hub was removed while a send to it was in progress");
            pending.removeFirst().done();
            replaced.get(DONE_MS, TimeUnit.MILLISECONDS);
            sender.join(DONE_MS);

            assertEquals(0, sequenceNumber(first));
            // The send that waited reached the hub in the gap, and has no number, or the new hub, and has its first.
            Object number = annotations(waited.get()).get("x-opt-sequence-number");
            assertTrue(number == null || number.equals(0L), "numbered in the removed hub's stream: " + number);
            pending.forEach(IOCallback::done);
            assertEquals(number == null ? 0L : 1L, sequenceNumber(send(running, "eh2")));
        } finally {
            management.shutdownNow();
        }
    }

    @Test
    @DisplayName("a hub whose send does not finish in time is not removed")
    void aRemovalDoesNotWaitForEver() throws Exception {
        ActiveMQServerPlugin running = newPlugin(callback -> { }, SHORT_TURN_TIMEOUT);
        send(running, "eh2");
        InvocationTargetException refused =
                assertThrows(InvocationTargetException.class, () -> change(running, "remove", "eh2"));
        assertInstanceOf(IllegalStateException.class, refused.getCause());
    }

    private static Object stampedPartition(ActiveMQServerPlugin running) throws Exception {
        return brokerProperty(send(running, "late"), "floci_partition");
    }

    private static void change(ActiveMQServerPlugin running, String operation, String argument) throws Exception {
        running.getClass().getMethod(operation, String.class).invoke(running, argument);
    }

    /** A send whose thread is interrupted while it waits fails as well, and keeps the interrupt. */
    @Test
    @DisplayName("a send interrupted while it waits for the partition's turn fails as busy and takes no number")
    void anInterruptedSendFails() throws Exception {
        List<IOCallback> pending = new CopyOnWriteArrayList<>();
        ActiveMQServerPlugin ordered = newPlugin(pending::add);
        AMQPMessage first = send(ordered, "eh1/Partitions/0");
        AMQPStandardMessage interrupted = message("eh1/Partitions/0", Map.of());
        ServerSession session = mock(ServerSession.class);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicBoolean stillInterrupted = new AtomicBoolean();
        Thread waiting = new Thread(() -> {
            try {
                ordered.beforeSend(session, null, interrupted, false, false);
            } catch (Throwable e) {
                failure.set(e);
                stillInterrupted.set(Thread.currentThread().isInterrupted());
            }
        });
        waiting.start();
        awaitWaiting(waiting);

        waiting.interrupt();
        waiting.join(DONE_MS);

        assertServerBusy(failure.get());
        assertTrue(stillInterrupted.get(), "the send cleared the thread's interrupt");
        assertNull(annotations(interrupted).get("x-opt-sequence-number"), "the interrupted send took a number");
        pending.forEach(IOCallback::done);
        assertEquals(sequenceNumber(first) + 1, sequenceNumber(send(ordered, "eh1/Partitions/0")));
    }

    private static void assertServerBusy(Throwable failure) {
        ActiveMQAMQPException busy = assertInstanceOf(ActiveMQAMQPException.class, failure);
        assertEquals(SERVER_BUSY, busy.getAmqpError().toString());
    }

    /** Waits until {@code thread} blocks, which here is the wait for a partition's turn. */
    private static void awaitWaiting(Thread thread) throws InterruptedException {
        long deadline = System.currentTimeMillis() + DONE_MS;
        while (thread.getState() != Thread.State.WAITING && thread.getState() != Thread.State.TIMED_WAITING) {
            assertTrue(System.currentTimeMillis() < deadline, "the send never waited for the partition's turn");
            Thread.sleep(10);
        }
    }

    private static AMQPMessage send(String address, Map<String, Object> applicationProperties) throws Exception {
        return send(plugin, address, applicationProperties);
    }

    private static AMQPMessage send(ActiveMQServerPlugin to, String address) throws Exception {
        return send(to, address, Map.of());
    }

    /** Calls the plugin as {@code ServerSessionImpl.send} does, around a routing that succeeds. */
    private static AMQPMessage send(ActiveMQServerPlugin to, String address,
                                    Map<String, Object> applicationProperties) throws Exception {
        AMQPStandardMessage amqp = message(address, applicationProperties);
        ServerSession session = mock(ServerSession.class);
        to.beforeSend(session, null, amqp, false, false);
        to.afterSend(session, null, amqp, false, false, RoutingStatus.OK);
        return amqp;
    }

    private static AMQPStandardMessage message(String address, Map<String, Object> applicationProperties) {
        Message message = Proton.message();
        message.setMessageId("message-1");
        message.setApplicationProperties(new ApplicationProperties(new HashMap<>(applicationProperties)));
        byte[] buffer = new byte[1024];
        int size = message.encode(buffer, 0, buffer.length);
        AMQPStandardMessage amqp = new AMQPStandardMessage(0, Arrays.copyOf(buffer, size), null);
        amqp.setAddress(address);
        return amqp;
    }

    private static long sequenceNumber(AMQPMessage event) {
        return (Long) annotations(event).get("x-opt-sequence-number");
    }

    /** The message as its receiver decodes it: from the bytes the broker sends. */
    private static Message onTheWire(AMQPMessage message) {
        ReadableBuffer data = message.getSendBuffer(1, null);
        byte[] bytes = new byte[data.remaining()];
        data.get(bytes);
        Message decoded = Proton.message();
        decoded.decode(bytes, 0, bytes.length);
        return decoded;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> applicationProperties(AMQPMessage message) {
        return onTheWire(message).getApplicationProperties().getValue();
    }

    private static Map<String, Object> annotations(AMQPMessage message) {
        MessageAnnotations annotations = onTheWire(message).getMessageAnnotations();
        Map<String, Object> byName = new HashMap<>();
        if (annotations != null) {
            annotations.getValue().forEach((Symbol key, Object value) -> byName.put(key.toString(), value));
        }
        return byName;
    }

    /**
     * The {@code floci_*} properties the broker keeps and does not send. Artemis keeps properties of
     * its own there too, such as the address, so the others are left out.
     */
    private static Set<String> flociBrokerProperties(AMQPMessage message) {
        TypedProperties properties = message.getExtraProperties();
        return properties == null ? Set.of()
                : properties.getPropertyNames().stream()
                        .map(SimpleString::toString)
                        .filter(name -> name.startsWith("floci_"))
                        .collect(Collectors.toSet());
    }

    /** A property the broker keeps and does not send: a SimpleString value reads as a String. */
    private static Object brokerProperty(AMQPMessage message, String name) {
        Object value = message.getExtraProperties().getProperty(SimpleString.of(name));
        return value instanceof SimpleString string ? string.toString() : value;
    }
}
