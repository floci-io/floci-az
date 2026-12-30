package io.floci.az.services.servicebus;

import org.apache.activemq.artemis.api.core.Message;
import org.apache.activemq.artemis.api.core.SimpleString;
import org.apache.activemq.artemis.core.filter.impl.FilterImpl;
import org.apache.activemq.artemis.core.persistence.StorageManager;
import org.apache.activemq.artemis.core.postoffice.Binding;
import org.apache.activemq.artemis.core.postoffice.PostOffice;
import org.apache.activemq.artemis.core.postoffice.QueueBinding;
import org.apache.activemq.artemis.core.server.ActiveMQServer;
import org.apache.activemq.artemis.core.server.MessageReference;
import org.apache.activemq.artemis.core.server.Queue;
import org.apache.activemq.artemis.core.server.RoutingContext;
import org.apache.activemq.artemis.core.server.impl.AddressInfo;
import org.apache.activemq.artemis.core.server.plugin.ActiveMQServerPlugin;
import org.apache.activemq.artemis.protocol.amqp.broker.AMQPMessage;
import org.apache.activemq.artemis.protocol.amqp.broker.AMQPStandardMessage;
import org.apache.activemq.artemis.utils.collections.LinkedListIterator;
import org.apache.qpid.proton.Proton;
import org.apache.qpid.proton.amqp.Binary;
import org.apache.qpid.proton.amqp.Symbol;
import org.apache.qpid.proton.amqp.messaging.AmqpValue;
import org.apache.qpid.proton.amqp.messaging.ApplicationProperties;
import org.apache.qpid.proton.amqp.messaging.MessageAnnotations;
import org.apache.qpid.proton.amqp.messaging.Properties;
import org.apache.qpid.proton.codec.ReadableBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The broker answers the requests on a Service Bus entity management node itself, in a plugin:
 * peek and scheduled messages as Azure does, and any operation floci-az does not implement with 501. The response
 * carries the stamp of the requesting connection, which keeps it to that connection, but Azure
 * sends no stamp, so the client must receive the response without it.
 */
class ServiceBusManagementPluginTest {

    private static final String PROPERTY = "floci_connection_id";

    @Test
    @DisplayName("a peek response reaches only the requesting connection, and without the stamp")
    void peekResponseKeepsTheStampOffTheWire() throws Exception {
        // No queue has that name, so the plugin answers 404, which is a response like any other.
        AMQPMessage response = answer(request("com.microsoft:peek-message",
                Map.of("from-sequence-number", 0L, "message-count", 1)), mock(RoutingContext.class));

        assertEquals(Map.of("statusCode", 404, "statusDescription", "Not Found"), propertiesOnTheWire(response));
        assertTrue(FilterImpl.createFilter(PROPERTY + " = 'requesting-connection'").match(response));
        assertFalse(FilterImpl.createFilter(PROPERTY + " = 'another-connection'").match(response));
    }

    /**
     * An operation nobody answers would leave the client waiting for a reply until it timed out.
     * The request itself must not reach the client either.
     */
    @Test
    @DisplayName("any other operation gets 501, which names the operation, and only the requesting connection receives it")
    void otherOperationsAreNotImplemented() throws Exception {
        RoutingContext context = mock(RoutingContext.class);

        AMQPMessage response = answer(request("com.microsoft:get-session-state", Map.of()), context);

        verify(context).clear();
        assertEquals("request-1", response.getProperties().getCorrelationId());
        assertEquals(Map.of("statusCode", 501,
                "statusDescription", "floci-az does not implement the operation 'com.microsoft:get-session-state'"),
                propertiesOnTheWire(response));
        assertTrue(FilterImpl.createFilter(PROPERTY + " = 'requesting-connection'").match(response));
        assertFalse(FilterImpl.createFilter(PROPERTY + " = 'another-connection'").match(response));
    }

    @Test
    @DisplayName("a rule request goes on to the rule responder, with the address its reply goes back to")
    void ruleRequestsAreForwardedToTheRuleResponder() throws Exception {
        RoutingContext context = mock(RoutingContext.class);

        AMQPMessage forwarded = answer(request("com.microsoft:enumerate-rules", Map.of("top", 100)), context);

        verify(context).clear();
        assertEquals("$rules-intercept", forwarded.getAddress());
        assertEquals("request-1", forwarded.getProperties().getMessageId());
        assertEquals(Map.of("operation", "com.microsoft:enumerate-rules", PROPERTY, "requesting-connection",
                "floci_reply_address", "orders/$management"), propertiesOnTheWire(forwarded));
    }

    /**
     * Each scheduled message is routed to the entity under a sequence number of its own, which is
     * the broker message id, and keeps the scheduled enqueue time the broker holds it until.
     */
    @Test
    void scheduleRoutesEachMessageToTheEntityAndRepliesWithItsSequenceNumber() throws Exception {
        ActiveMQServer server = mock(ActiveMQServer.class, RETURNS_DEEP_STUBS);
        when(server.getStorageManager().generateID()).thenReturn(41L, 42L, 43L);
        long scheduledTime = System.currentTimeMillis() + 60_000;
        List<Map<String, Object>> messages = List.of(
                Map.of("message-id", "a", "message", encodedMessage("a", scheduledTime)),
                Map.of("message-id", "b", "message", encodedMessage("b", scheduledTime)));

        List<Message> routed = route(server, request("com.microsoft:schedule-message", Map.of("messages", messages)));

        assertEquals(3, routed.size());
        assertEquals("orders", routed.get(0).getAddress());
        assertEquals("a", ((AMQPMessage) routed.get(0)).getProperties().getMessageId());
        assertEquals(41L, routed.get(0).getMessageID());
        assertEquals(41L, ((AMQPMessage) routed.get(0)).getExtraProperties()
                .getLongProperty(SimpleString.of("floci_scheduled_sequence_number")));
        assertEquals(new Date(scheduledTime), ((AMQPMessage) routed.get(0)).getMessageAnnotations().getValue()
                .get(Symbol.valueOf("x-opt-scheduled-enqueue-time")));
        assertEquals(42L, routed.get(1).getMessageID());
        AMQPMessage response = (AMQPMessage) routed.get(2);
        assertEquals(Map.of("statusCode", 200, "statusDescription", "OK"), propertiesOnTheWire(response));
        // An AMQP array of long, as the SDKs read it.
        assertArrayEquals(new long[]{41L, 42L},
                (long[]) ((Map<?, ?>) ((AmqpValue) response.getBody()).getValue()).get("sequence-numbers"));
    }

    @Test
    void scheduleKeepsOneOfTheNamesThatDifferOnlyByCase() throws Exception {
        ActiveMQServer server = mock(ActiveMQServer.class, RETURNS_DEEP_STUBS);
        org.apache.qpid.proton.message.Message sent = Proton.message();
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("Test", "v1");
        properties.put("tesT", "v2");
        sent.setApplicationProperties(new ApplicationProperties(properties));
        sent.setBody(new AmqpValue("payload"));
        byte[] buffer = new byte[1024];
        Binary encoded = new Binary(buffer, 0, sent.encode(buffer, 0, buffer.length));

        List<Message> routed = route(server, request("com.microsoft:schedule-message",
                Map.of("messages", List.of(Map.of("message-id", "a", "message", encoded)))));

        assertEquals(Map.of("Test", "v2"), ((AMQPMessage) routed.get(0)).getApplicationProperties().getValue());
    }

    @Test
    void scheduleWithoutMessagesIsABadRequest() throws Exception {
        ActiveMQServer server = mock(ActiveMQServer.class, RETURNS_DEEP_STUBS);

        List<Message> routed = route(server, request("com.microsoft:schedule-message", Map.of("messages", List.of())));

        assertEquals(1, routed.size());
        assertEquals(400, propertiesOnTheWire((AMQPMessage) routed.get(0)).get("statusCode"));
    }

    /**
     * A topic reaches each subscription through diverts, which copy the message under a new id;
     * the copies carry the stamp of the sequence number the schedule reply gave. Another scheduled
     * message, a dead-letter queue and another entity are left alone.
     */
    @Test
    void cancelRemovesTheScheduledCopyFromEverySubscriptionOfATopic() throws Exception {
        ActiveMQServer server = mock(ActiveMQServer.class, RETURNS_DEEP_STUBS);
        Queue first = queue("orders/Subscriptions/first", scheduled(101L, 7L), scheduled(102L, 8L));
        Queue second = queue("orders/Subscriptions/second", scheduled(201L, 7L));
        Queue deadLetters = queue("orders/Subscriptions/first/$DeadLetterQueue", scheduled(301L, 7L));
        Queue other = queue("ordersarchive", scheduled(7L, null));
        List<Binding> bindings = List.of(binding(first), binding(second), binding(deadLetters), binding(other));
        when(server.getPostOffice().getAllBindings()).thenAnswer(invocation -> bindings.stream());

        List<Message> routed = route(server, cancel(7L));

        verify(first).deleteReference(101L);
        verify(second).deleteReference(201L);
        verify(first, never()).deleteReference(102L);
        verify(deadLetters, never()).deleteReference(anyLong());
        verify(other, never()).deleteReference(anyLong());
        assertEquals(Map.of("statusCode", 200, "statusDescription", "OK"),
                propertiesOnTheWire((AMQPMessage) routed.getLast()));
    }

    /** A message sent with a scheduled enqueue time carries no stamp: its broker id is its sequence number. */
    @Test
    void cancelRemovesAMessageSentWithAScheduledEnqueueTime() throws Exception {
        ActiveMQServer server = mock(ActiveMQServer.class, RETURNS_DEEP_STUBS);
        Queue orders = queue("orders", scheduled(8L, null));
        List<Binding> bindings = List.of(binding(orders));
        when(server.getPostOffice().getAllBindings()).thenAnswer(invocation -> bindings.stream());

        List<Message> routed = route(server, cancel(8L));

        verify(orders).deleteReference(8L);
        assertEquals(200, propertiesOnTheWire((AMQPMessage) routed.getLast()).get("statusCode"));
    }

    /**
     * As Azure answers: a number that names no message still scheduled (unknown, cancelled, or
     * already enqueued) fails the whole request with MessageNotFound, and the scheduled numbers
     * beside it are not cancelled.
     */
    @Test
    void cancellingANumberNotScheduledIsMessageNotFoundAndCancelsNothing() throws Exception {
        ActiveMQServer server = mock(ActiveMQServer.class, RETURNS_DEEP_STUBS);
        Queue orders = queue("orders", scheduled(7L, 7L));
        List<Binding> bindings = List.of(binding(orders));
        when(server.getPostOffice().getAllBindings()).thenAnswer(invocation -> bindings.stream());

        List<Message> routed = route(server, cancel(7L, 99L));

        verify(orders, never()).deleteReference(anyLong());
        assertEquals(Map.of("statusCode", 404,
                        "statusDescription", "Messages not found. One or more sequence numbers missing.",
                        "errorCondition", Symbol.valueOf("com.microsoft:message-not-found")),
                propertiesOnTheWire((AMQPMessage) routed.getLast()));
    }

    /**
     * Two cancels of one number that overlap: the first holds its check open until the second has
     * arrived, so without a shared lock both would find the message and both would succeed.
     */
    @Test
    void overlappingCancelsOfOneNumberLetOnlyOneSucceed() throws Exception {
        // Plain mocks, all stubbed before the threads start: a deep stub records the stub for a call
        // it has not seen yet on the shared mock, and Mockito stubbing is not thread safe, so two
        // threads calling at once could give one call the answer stubbed for the other.
        ActiveMQServer server = mock(ActiveMQServer.class);
        PostOffice postOffice = mock(PostOffice.class);
        StorageManager storageManager = mock(StorageManager.class);
        when(server.getPostOffice()).thenReturn(postOffice);
        when(server.getStorageManager()).thenReturn(storageManager);
        SimpleString entity = SimpleString.of("orders");
        when(postOffice.getAddressInfo(entity)).thenReturn(new AddressInfo(entity));
        MessageReference reference = scheduled(7L, 7L);
        List<MessageReference> scheduledReferences = new CopyOnWriteArrayList<>(List.of(reference));
        CountDownLatch bothArrived = new CountDownLatch(2);
        Queue orders = mock(Queue.class);
        when(orders.getName()).thenReturn(SimpleString.of("orders"));
        when(orders.getScheduledMessages()).thenAnswer(invocation -> {
            bothArrived.countDown();
            bothArrived.await(500, TimeUnit.MILLISECONDS);
            return new ArrayList<>(scheduledReferences);
        });
        when(orders.deleteReference(7L)).thenAnswer(invocation -> scheduledReferences.remove(reference));
        List<Binding> bindings = List.of(binding(orders));
        when(postOffice.getAllBindings()).thenAnswer(invocation -> bindings.stream());

        try (URLClassLoader loader = jarLoader()) {
            ActiveMQServerPlugin plugin = (ActiveMQServerPlugin) Class.forName(
                    "io.floci.az.artemis.ServiceBusManagementPlugin", true, loader)
                    .getDeclaredConstructor().newInstance();
            plugin.registered(server);
            Callable<Void> cancel = () -> {
                plugin.beforeMessageRoute(cancel(7L), mock(RoutingContext.class), false, false);
                return null;
            };
            ExecutorService executor = Executors.newFixedThreadPool(2);
            try {
                for (Future<Void> done : executor.invokeAll(List.of(cancel, cancel))) {
                    done.get();
                }
            } finally {
                executor.shutdownNow();
            }
        }

        ArgumentCaptor<Message> routed = ArgumentCaptor.forClass(Message.class);
        verify(postOffice, times(2)).route(routed.capture(), eq(false));
        assertEquals(List.of(200, 404), routed.getAllValues().stream()
                .map(response -> (Integer) propertiesOnTheWire((AMQPMessage) response).get("statusCode"))
                .sorted().toList());
        verify(orders, times(1)).deleteReference(7L);
    }

    /** Azure peeks a scheduled message in sequence order with the active ones, marked as scheduled. */
    @Test
    void peekReturnsScheduledMessagesInSequenceOrderMarkedAsScheduled() throws Exception {
        ActiveMQServer server = mock(ActiveMQServer.class, RETURNS_DEEP_STUBS);
        Queue orders = queue("orders", pending(2L));
        LinkedListIterator<MessageReference> iterator = mock(LinkedListIterator.class);
        MessageReference first = active(1L);
        MessageReference third = active(3L);
        when(iterator.hasNext()).thenReturn(true, true, false);
        when(iterator.next()).thenReturn(first, third);
        when(orders.browserIterator()).thenReturn(iterator);
        when(server.locateQueue(SimpleString.of("orders"))).thenReturn(orders);

        AMQPMessage response = (AMQPMessage) route(server, request("com.microsoft:peek-message",
                Map.of("from-sequence-number", 0L, "message-count", 10))).getLast();

        List<?> messages = (List<?>) ((Map<?, ?>) ((AmqpValue) response.getBody()).getValue()).get("messages");
        List<Map<Symbol, Object>> peeked = messages.stream()
                .map(entry -> decode((Binary) ((Map<?, ?>) entry).get("message")).getMessageAnnotations().getValue())
                .toList();
        assertEquals(List.of(1L, 2L, 3L),
                peeked.stream().map(annotations -> annotations.get(Symbol.valueOf("x-opt-sequence-number"))).toList());
        assertEquals(Arrays.asList(null, 2, null),
                peeked.stream().map(annotations -> annotations.get(Symbol.valueOf("x-opt-message-state"))).toList());
    }

    /** A topic holds its scheduled messages, so Azure shows none when a subscription is peeked. */
    @Test
    void peekOnASubscriptionLeavesScheduledMessagesOut() throws Exception {
        ActiveMQServer server = mock(ActiveMQServer.class, RETURNS_DEEP_STUBS);
        Queue subscription = queue("orders/Subscriptions/first", pending(2L));
        LinkedListIterator<MessageReference> iterator = mock(LinkedListIterator.class);
        MessageReference first = active(1L);
        when(iterator.hasNext()).thenReturn(true, false);
        when(iterator.next()).thenReturn(first);
        when(subscription.browserIterator()).thenReturn(iterator);
        when(server.locateQueue(SimpleString.of("orders/Subscriptions/first"))).thenReturn(subscription);
        AMQPMessage peek = request("com.microsoft:peek-message", Map.of("from-sequence-number", 0L, "message-count", 10));
        peek.setAddress("orders/Subscriptions/first/$management");

        AMQPMessage response = (AMQPMessage) route(server, peek).getLast();

        List<?> messages = (List<?>) ((Map<?, ?>) ((AmqpValue) response.getBody()).getValue()).get("messages");
        assertEquals(1, messages.size());
    }

    @Test
    void cancelOnAnUnknownEntityIsNotFound() throws Exception {
        ActiveMQServer server = mock(ActiveMQServer.class, RETURNS_DEEP_STUBS);
        when(server.getPostOffice().getAddressInfo(any(SimpleString.class))).thenReturn(null);

        List<Message> routed = route(server, request("com.microsoft:cancel-scheduled-message",
                Map.of("sequence-numbers", new Long[]{7L})));

        assertEquals(404, propertiesOnTheWire((AMQPMessage) routed.get(0)).get("statusCode"));
    }

    private static Queue queue(String name, MessageReference... scheduled) {
        Queue queue = mock(Queue.class);
        when(queue.getName()).thenReturn(SimpleString.of(name));
        when(queue.getScheduledMessages()).thenReturn(List.of(scheduled));
        return queue;
    }

    /** A scheduled reference, stamped with the sequence number the schedule reply gave, if any. */
    private static MessageReference scheduled(long messageId, Long stamp) {
        AMQPStandardMessage message = AMQPStandardMessage.createMessage(messageId, 0, null, null, null, null, null,
                null, null, new AmqpValue("scheduled"));
        if (stamp != null) {
            message.createExtraProperties().putLongProperty(SimpleString.of("floci_scheduled_sequence_number"), stamp);
        }
        MessageReference reference = mock(MessageReference.class);
        when(reference.getMessageID()).thenReturn(messageId);
        when(reference.getMessage()).thenReturn(message);
        return reference;
    }

    /** A message reference as the broker holds it in a queue, active or scheduled. */
    private static MessageReference active(long messageId) {
        AMQPStandardMessage message = AMQPStandardMessage.createMessage(messageId, 0, null, null, null, null, null,
                null, null, new AmqpValue("body"));
        message.setIngressTimestamp();
        MessageReference reference = mock(MessageReference.class);
        when(reference.getMessageID()).thenReturn(messageId);
        when(reference.getMessage()).thenReturn(message);
        return reference;
    }

    /** A reference the broker holds until its scheduled delivery time. */
    private static MessageReference pending(long messageId) {
        MessageReference reference = active(messageId);
        when(reference.getScheduledDeliveryTime()).thenReturn(System.currentTimeMillis() + 60_000);
        return reference;
    }

    private static org.apache.qpid.proton.message.Message decode(Binary encoded) {
        org.apache.qpid.proton.message.Message message = Proton.message();
        message.decode(encoded.getArray(), encoded.getArrayOffset(), encoded.getLength());
        return message;
    }

    private static AMQPMessage cancel(Long... sequenceNumbers) {
        return request("com.microsoft:cancel-scheduled-message", Map.of("sequence-numbers", sequenceNumbers));
    }

    private static Binding binding(Queue queue) {
        QueueBinding binding = mock(QueueBinding.class);
        when(binding.getQueue()).thenReturn(queue);
        return binding;
    }

    /** A message as an SDK encodes it into a schedule request, with its scheduled enqueue time. */
    private static Binary encodedMessage(String messageId, long scheduledTime) {
        org.apache.qpid.proton.message.Message message = Proton.message();
        Properties properties = new Properties();
        properties.setMessageId(messageId);
        message.setProperties(properties);
        message.setMessageAnnotations(new MessageAnnotations(
                Map.of(Symbol.valueOf("x-opt-scheduled-enqueue-time"), new Date(scheduledTime))));
        message.setBody(new AmqpValue("body-" + messageId));
        byte[] buffer = new byte[1024];
        int length = message.encode(buffer, 0, buffer.length);
        return new Binary(buffer, 0, length);
    }

    /** Runs one plugin on the requests in turn and returns every message it routes, the last response last. */
    private List<Message> route(ActiveMQServer server, AMQPMessage... requests) throws Exception {
        return route(server, mock(RoutingContext.class), requests);
    }

    private List<Message> route(ActiveMQServer server, RoutingContext context, AMQPMessage... requests)
            throws Exception {
        try (URLClassLoader loader = jarLoader()) {
            ActiveMQServerPlugin plugin = (ActiveMQServerPlugin) Class.forName(
                    "io.floci.az.artemis.ServiceBusManagementPlugin", true, loader)
                    .getDeclaredConstructor().newInstance();
            plugin.registered(server);

            for (AMQPMessage request : requests) {
                plugin.beforeMessageRoute(request, context, false, false);
            }
        }

        ArgumentCaptor<Message> routed = ArgumentCaptor.forClass(Message.class);
        verify(server.getPostOffice(), atLeastOnce()).route(routed.capture(), eq(false));
        return routed.getAllValues();
    }

    /** Runs the plugin on one request and returns the response it routes. */
    private AMQPMessage answer(AMQPMessage request, RoutingContext context) throws Exception {
        ActiveMQServer server = mock(ActiveMQServer.class, RETURNS_DEEP_STUBS);
        when(server.locateQueue(any(SimpleString.class))).thenReturn(null);
        return (AMQPMessage) route(server, context, request).getLast();
    }

    /** A request as the broker holds it: the AMQP layer has stamped it already. */
    private static AMQPMessage request(String operation, Map<String, Object> body) {
        Properties properties = new Properties();
        properties.setMessageId("request-1");
        AMQPStandardMessage request = AMQPStandardMessage.createMessage(0, 0, null, null, properties, null, null,
                Map.of("operation", operation, PROPERTY, "requesting-connection"), null, new AmqpValue(body));
        request.setAddress("orders/$management");
        return request;
    }

    /** The application properties as the client reads them: from the bytes the broker sends. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> propertiesOnTheWire(AMQPMessage message) {
        ReadableBuffer data = message.getSendBuffer(1, null);
        byte[] bytes = new byte[data.remaining()];
        data.get(bytes);
        // Proton's Message: the Artemis Message this file imports is a different type.
        org.apache.qpid.proton.message.Message decoded = Proton.message();
        decoded.decode(bytes, 0, bytes.length);
        return decoded.getApplicationProperties().getValue();
    }

    private URLClassLoader jarLoader() {
        URL jar = getClass().getResource(ServiceBusNamespaceManager.ARTEMIS_EXTENSION_RESOURCE);
        assertNotNull(jar, "Jar not found: " + ServiceBusNamespaceManager.ARTEMIS_EXTENSION_RESOURCE
                + "; the build writes it, so run the build");
        return new URLClassLoader(new URL[]{jar}, getClass().getClassLoader());
    }
}
