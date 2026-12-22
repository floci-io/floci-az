package io.floci.az.artemis;

import org.apache.activemq.artemis.api.core.Message;
import org.apache.activemq.artemis.api.core.SimpleString;
import org.apache.activemq.artemis.core.postoffice.QueueBinding;
import org.apache.activemq.artemis.core.server.ActiveMQServer;
import org.apache.activemq.artemis.core.server.MessageReference;
import org.apache.activemq.artemis.core.server.Queue;
import org.apache.activemq.artemis.core.server.RoutingContext;
import org.apache.activemq.artemis.core.server.plugin.ActiveMQServerPlugin;
import org.apache.activemq.artemis.protocol.amqp.broker.AMQPMessage;
import org.apache.activemq.artemis.protocol.amqp.broker.AMQPStandardMessage;
import org.apache.activemq.artemis.utils.collections.LinkedListIterator;
import org.apache.qpid.proton.Proton;
import org.apache.qpid.proton.amqp.Binary;
import org.apache.qpid.proton.amqp.Symbol;
import org.apache.qpid.proton.amqp.UnsignedInteger;
import org.apache.qpid.proton.amqp.messaging.AmqpValue;
import org.apache.qpid.proton.amqp.messaging.ApplicationProperties;
import org.apache.qpid.proton.amqp.messaging.Header;
import org.apache.qpid.proton.amqp.messaging.MessageAnnotations;
import org.apache.qpid.proton.amqp.messaging.Properties;

import java.nio.BufferOverflowException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Answers the requests on Service Bus entity management nodes ({@code {entity}/$management}).
 *
 * <p>It implements non-destructive peek, and scheduling and cancelling scheduled messages. Lock renewal, receive-by-sequence-number and
 * update-disposition are answered before routing, in the AMQP layer, so they never reach this
 * plugin. The rule operations of a subscription change the rules floci-az keeps, so they go on to
 * the rule responder in floci-az, which reads them from {@value #RULE_INTERCEPT_ADDRESS} and
 * replies on the request address. Every other operation gets 501 (Not Implemented),
 * which names the operation: a request that reached routing unanswered would otherwise reach no
 * one, and the client would wait for a reply until it timed out.
 */
public final class ServiceBusManagementPlugin implements ActiveMQServerPlugin {

    private static final System.Logger LOG =
            System.getLogger(ServiceBusManagementPlugin.class.getName());
    private static final String MANAGEMENT_SUFFIX = "/$management";
    private static final String PEEK_OPERATION = "com.microsoft:peek-message";
    private static final String SCHEDULE_OPERATION = "com.microsoft:schedule-message";
    private static final String CANCEL_SCHEDULED_OPERATION = "com.microsoft:cancel-scheduled-message";
    private static final String SEQUENCE_NUMBERS = "sequence-numbers";
    private static final SimpleString SCHEDULED_SEQUENCE_NUMBER = SimpleString.of("floci_scheduled_sequence_number");
    private static final String SUBSCRIPTIONS_SEGMENT = "/Subscriptions/";
    private static final String DEAD_LETTER_QUEUE_SUFFIX = "/$DeadLetterQueue";
    private static final Set<String> RULE_OPERATIONS = Set.of(
            "com.microsoft:add-rule", "com.microsoft:remove-rule", "com.microsoft:enumerate-rules");
    /**
     * The queue the rule responder in floci-az reads rule requests from. The name is duplicated in
     * {@code ServiceBusConfigGenerator}, which declares it, and in {@code ServiceBusRuleResponder}.
     */
    static final String RULE_INTERCEPT_ADDRESS = "$rules-intercept";
    /** The address a forwarded rule request came to, which its reply goes back to. */
    private static final String REPLY_ADDRESS_PROPERTY = "floci_reply_address";
    private static final String OPERATION = "operation";
    private static final String FROM_SEQUENCE_NUMBER = "from-sequence-number";
    private static final String MESSAGE_COUNT = "message-count";
    private static final String SESSION_ID = "session-id";
    private static final String OMIT_MESSAGE_BODY = "omit-message-body";
    private static final String MESSAGES = "messages";
    private static final String MESSAGE = "message";
    private static final String STATUS_CODE = "statusCode";
    private static final String STATUS_DESCRIPTION = "statusDescription";
    private static final String ERROR_CONDITION = "errorCondition";
    private static final int NOT_IMPLEMENTED = 501;
    /**
     * The id of the connection that sent the request, stamped by the AMQP layer. The name is
     * duplicated from {@code AmqpReplyRouting}, which is built into the AMQP protocol jar.
     */
    private static final String CONNECTION_ID_PROPERTY = "floci_connection_id";
    private static final SimpleString CONNECTION_ID = SimpleString.of(CONNECTION_ID_PROPERTY);
    private static final int MAX_MESSAGE_COUNT = 250;
    private static final int MAX_RESPONSE_PAYLOAD_BYTES = 1_048_576;
    private static final Symbol SEQUENCE_NUMBER = Symbol.valueOf("x-opt-sequence-number");
    private static final Symbol ENQUEUED_TIME = Symbol.valueOf("x-opt-enqueued-time");

    private static final Symbol MESSAGE_STATE = Symbol.valueOf("x-opt-message-state");
    private static final int SCHEDULED_STATE = 2;
    private static final Symbol MESSAGE_NOT_FOUND = Symbol.valueOf("com.microsoft:message-not-found");

    private volatile ActiveMQServer server;
    /** Makes each cancel check and delete its numbers as one step, so two cancels of one number cannot both succeed. */
    private final Object cancelLock = new Object();
    @Override
    public void registered(ActiveMQServer registeredServer) {
        server = registeredServer;
    }

    @Override
    public void unregistered(ActiveMQServer unregisteredServer) {
        server = null;
    }

    @Override
    public void beforeMessageRoute(
            Message message, RoutingContext context, boolean direct, boolean rejectDuplicates) {
        if (!(message instanceof AMQPMessage request) || !isManagementRequest(request)) {
            return;
        }

        // The multicast management address lets Artemis create one response subscription per
        // client. Requests are answered here and must never reach those subscriptions.
        context.clear();
        String operation = operation(request);
        try {
            if (PEEK_OPERATION.equals(operation)) {
                sendPeekResponse(request);
            } else if (SCHEDULE_OPERATION.equals(operation)) {
                sendScheduleResponse(request);
            } else if (CANCEL_SCHEDULED_OPERATION.equals(operation)) {
                sendCancelScheduledResponse(request);
            } else if (RULE_OPERATIONS.contains(operation)) {
                forwardRuleRequest(request);
            } else {
                sendResponse(request, NOT_IMPLEMENTED,
                        "floci-az does not implement the operation '" + operation + "'", Map.of());
            }
        } catch (IllegalArgumentException e) {
            LOG.log(System.Logger.Level.WARNING, "Invalid Service Bus management request", e);
            sendErrorResponse(request, 400, "Bad Request");
        } catch (Exception e) {
            LOG.log(System.Logger.Level.ERROR, "Could not process Service Bus management request", e);
            sendErrorResponse(request, 500, "Internal Server Error");
        }
    }

    /**
     * Sends a rule request on to the rule responder, with the address its reply goes back to. The
     * copy keeps the stamp of the requesting connection, which the responder copies onto its reply.
     */
    private void forwardRuleRequest(AMQPMessage request) throws Exception {
        ActiveMQServer activeServer = requireServer();
        AMQPMessage forwarded = (AMQPMessage) request.copy(activeServer.getStorageManager().generateID());
        forwarded.putStringProperty(REPLY_ADDRESS_PROPERTY, request.getAddress());
        // An AMQP message is sent from its encoded form, so the responder would not see the
        // property unless the message is encoded again.
        forwarded.reencode();
        forwarded.setAddress(RULE_INTERCEPT_ADDRESS);
        activeServer.getPostOffice().route(forwarded, false);
    }

    private void sendErrorResponse(AMQPMessage request, int statusCode, String description) {
        try {
            sendResponse(request, statusCode, description, Map.of());
        } catch (Exception responseError) {
            LOG.log(System.Logger.Level.ERROR,
                    "Could not send Service Bus management error response", responseError);
        }
    }

    /** A request names its operation; a reply, which goes to the same address, never does. */
    private static boolean isManagementRequest(AMQPMessage request) {
        String address = request.getAddress();
        return address != null && address.endsWith(MANAGEMENT_SUFFIX) && operation(request) != null;
    }

    private static String operation(AMQPMessage request) {
        ApplicationProperties applicationProperties = request.getApplicationProperties();
        Object operation = applicationProperties == null ? null : applicationProperties.getValue().get(OPERATION);
        return operation == null ? null : operation.toString();
    }

    private void sendPeekResponse(AMQPMessage request) throws Exception {
        Map<?, ?> body = requestBody(request);
        long fromSequenceNumber = number(body, FROM_SEQUENCE_NUMBER).longValue();
        int requestedMessageCount = number(body, MESSAGE_COUNT).intValue();
        if (fromSequenceNumber < 0 || requestedMessageCount <= 0) {
            sendResponse(request, 400, "Bad Request", Map.of());
            return;
        }
        int messageCount = Math.min(requestedMessageCount, MAX_MESSAGE_COUNT);

        String entityPath = entityPath(request);
        ActiveMQServer activeServer = requireServer();
        Queue queue = activeServer.locateQueue(SimpleString.of(entityPath));
        if (queue == null) {
            sendResponse(request, 404, "Not Found", Map.of());
            return;
        }

        String sessionId = body.get(SESSION_ID) instanceof String value ? value : null;
        boolean omitMessageBody = Boolean.TRUE.equals(body.get(OMIT_MESSAGE_BODY));
        List<Map<String, Object>> messages = browse(
                queue, fromSequenceNumber, messageCount, sessionId, omitMessageBody);
        if (messages.isEmpty()) {
            sendResponse(request, 204, "No Content", Map.of());
            return;
        }
        sendResponse(request, 200, "OK", Map.of(MESSAGES, messages));
    }

    /**
     * Routes each message to the entity as a send would, and replies with the sequence numbers.
     * The message carries its scheduled enqueue time, which the broker holds it until. The
     * sequence number is the broker message id, so it is assigned here rather than by a session.
     */
    private void sendScheduleResponse(AMQPMessage request) throws Exception {
        ActiveMQServer activeServer = requireServer();
        SimpleString entity = SimpleString.of(entityPath(request));
        if (activeServer.getPostOffice().getAddressInfo(entity) == null) {
            sendResponse(request, 404, "Not Found", Map.of());
            return;
        }
        List<AMQPStandardMessage> messages = new ArrayList<>();
        for (Object entry : list(requestBody(request).get(MESSAGES))) {
            if (!(entry instanceof Map<?, ?> map) || !(map.get(MESSAGE) instanceof Binary encoded)
                    || encoded.getLength() == 0) {
                throw new IllegalArgumentException("Each scheduled message must carry its encoded 'message'");
            }
            int start = encoded.getArrayOffset();
            messages.add(new AMQPStandardMessage(AMQPMessage.DEFAULT_MESSAGE_FORMAT,
                    Arrays.copyOfRange(encoded.getArray(), start, start + encoded.getLength()), null));
        }
        if (messages.isEmpty()) {
            throw new IllegalArgumentException("Schedule request has no messages");
        }
        boolean ingressTimestamp = activeServer.getAddressSettingsRepository()
                .getMatch(entity.toString()).isEnableIngressTimestamp();
        // Boxed: Proton encodes an Object[] as an AMQP array, and a long[] not at all.
        Long[] sequenceNumbers = new Long[messages.size()];
        for (int i = 0; i < messages.size(); i++) {
            AMQPStandardMessage message = messages.get(i);
            long sequenceNumber = activeServer.getStorageManager().generateID();
            message.setMessageID(sequenceNumber);
            // A broker property: diverts copy it onto every subscription's copy, and it is never sent.
            message.createExtraProperties().putLongProperty(SCHEDULED_SEQUENCE_NUMBER, sequenceNumber);
            message.setAddress(entity);
            if (ingressTimestamp) {
                message.setIngressTimestamp();
                message.reencode();
            }
            ServiceBusPropertyNamePlugin.collapse(message);
            activeServer.getPostOffice().route(message, false);
            sequenceNumbers[i] = sequenceNumber;
        }
        sendResponse(request, 200, "OK", Map.of(SEQUENCE_NUMBERS, sequenceNumbers));
    }

    /**
     * Removes each scheduled message from the queue, or from every subscription of the topic. A
     * topic reaches its subscriptions through diverts, which copy the message under new ids, so a
     * copy is found by the stamp it inherits. As in Azure, a number that names no message still
     * scheduled (unknown, cancelled, or already enqueued) fails the whole request with
     * MessageNotFound, and nothing in it is cancelled.
     */
    private void sendCancelScheduledResponse(AMQPMessage request) throws Exception {
        List<Long> sequenceNumbers = sequenceNumbers(requestBody(request).get(SEQUENCE_NUMBERS));
        ActiveMQServer activeServer = requireServer();
        String entity = entityPath(request);
        if (activeServer.getPostOffice().getAddressInfo(SimpleString.of(entity)) == null) {
            sendResponse(request, 404, "Not Found", Map.of());
            return;
        }
        String subscriptions = entity + SUBSCRIPTIONS_SEGMENT;
        List<Queue> queues = activeServer.getPostOffice().getAllBindings()
                .filter(QueueBinding.class::isInstance)
                .map(binding -> ((QueueBinding) binding).getQueue())
                .filter(queue -> {
                    String name = queue.getName().toString();
                    return name.equals(entity)
                            || name.startsWith(subscriptions) && !name.endsWith(DEAD_LETTER_QUEUE_SUFFIX);
                })
                .toList();
        synchronized (cancelLock) {
            cancelScheduled(request, queues, sequenceNumbers);
        }
    }

    private void cancelScheduled(AMQPMessage request, List<Queue> queues, List<Long> sequenceNumbers)
            throws Exception {
        Set<Long> found = new HashSet<>();
        for (Queue queue : queues) {
            for (MessageReference reference : queue.getScheduledMessages()) {
                found.add(scheduledSequenceNumber(reference));
            }
        }
        if (!found.containsAll(sequenceNumbers)) {
            sendResponse(request, 404, "Messages not found. One or more sequence numbers missing.",
                    MESSAGE_NOT_FOUND, Map.of());
            return;
        }
        for (Queue queue : queues) {
            // deleteReference also deletes an active message. Artemis releases a scheduled message
            // into the queue under the queue's own lock, so under it a message is either still
            // scheduled or not found, never active.
            synchronized (queue) {
                for (MessageReference reference : queue.getScheduledMessages()) {
                    if (sequenceNumbers.contains(scheduledSequenceNumber(reference))) {
                        queue.deleteReference(reference.getMessageID());
                    }
                }
            }
        }
        sendResponse(request, 200, "OK", Map.of());
    }

    private static long scheduledSequenceNumber(MessageReference reference) {
        if (reference.getMessage() instanceof AMQPMessage message && message.getExtraProperties() != null
                && message.getExtraProperties().getProperty(SCHEDULED_SEQUENCE_NUMBER) instanceof Long stamp) {
            return stamp;
        }
        return reference.getMessageID();
    }

    private static List<Long> sequenceNumbers(Object value) {
        List<Long> numbers = new ArrayList<>();
        if (value instanceof long[] array) {
            for (long number : array) {
                numbers.add(number);
            }
        } else {
            for (Object number : list(value)) {
                if (!(number instanceof Number numeric)) {
                    throw new IllegalArgumentException("sequence-numbers must contain longs");
                }
                numbers.add(numeric.longValue());
            }
        }
        if (numbers.isEmpty()) {
            throw new IllegalArgumentException("sequence-numbers is required");
        }
        return numbers;
    }

    private static List<?> list(Object value) {
        return value instanceof Object[] array ? List.of(array) : value instanceof List<?> items ? items : List.of();
    }

    private static String entityPath(AMQPMessage request) {
        String address = request.getAddress();
        return normalizeEntityPath(address.substring(0, address.length() - MANAGEMENT_SUFFIX.length()));
    }

    private static Map<?, ?> requestBody(AMQPMessage request) {
        if (request.getBody() instanceof AmqpValue value && value.getValue() instanceof Map<?, ?> map) {
            return map;
        }
        throw new IllegalArgumentException("Management request body must be an AMQP map");
    }

    private static Number number(Map<?, ?> body, String key) {
        Object value = body.get(key);
        if (value instanceof Number number) {
            return number;
        }
        throw new IllegalArgumentException("Peek request is missing numeric '" + key + "'");
    }

    private static List<Map<String, Object>> browse(
            Queue queue,
            long fromSequenceNumber,
            int messageCount,
            String sessionId,
            boolean omitMessageBody) {
        // Azure peeks a queue's scheduled messages too, in sequence order with the active ones; a
        // topic holds its scheduled messages, so a subscription shows none. At most messageCount
        // active messages can be returned, so the browse stops there.
        List<MessageReference> candidates = new ArrayList<>();
        try (LinkedListIterator<MessageReference> iterator = queue.browserIterator()) {
            while (iterator.hasNext() && candidates.size() < messageCount) {
                MessageReference reference = iterator.next();
                if (isPeekable(reference, fromSequenceNumber, sessionId)) {
                    candidates.add(reference);
                }
            }
        }
        List<MessageReference> scheduledReferences = queue.getName().toString().contains(SUBSCRIPTIONS_SEGMENT)
                ? List.of() : queue.getScheduledMessages();
        for (MessageReference reference : scheduledReferences) {
            if (isPeekable(reference, fromSequenceNumber, sessionId)) {
                candidates.add(reference);
            }
        }
        candidates.sort(Comparator.comparingLong(MessageReference::getMessageID));

        List<Map<String, Object>> messages = new ArrayList<>(messageCount);
        int responsePayloadBytes = 0;
        for (MessageReference reference : candidates) {
            if (messages.size() == messageCount) {
                break;
            }
            byte[] encodedMessage = encodePeekedMessage((AMQPMessage) reference.getMessage(), reference,
                    reference.getScheduledDeliveryTime() > 0, omitMessageBody);
            if (!messages.isEmpty()
                    && encodedMessage.length > MAX_RESPONSE_PAYLOAD_BYTES - responsePayloadBytes) {
                break;
            }
            messages.add(Map.of(MESSAGE, new Binary(encodedMessage)));
            responsePayloadBytes += encodedMessage.length;
        }
        return messages;
    }

    private static boolean isPeekable(MessageReference reference, long fromSequenceNumber, String sessionId) {
        return reference.getMessageID() >= fromSequenceNumber
                && reference.getMessage() instanceof AMQPMessage source
                && matchesSession(source, sessionId);
    }

    private static boolean matchesSession(AMQPMessage source, String sessionId) {
        if (sessionId == null) {
            return true;
        }
        Properties properties = source.getProperties();
        return properties != null && sessionId.equals(properties.getGroupId());
    }

    private static byte[] encodePeekedMessage(
            AMQPMessage source, MessageReference reference, boolean scheduled, boolean omitMessageBody) {
        // Proton's Message: the Artemis Message this file imports is a different type.
        org.apache.qpid.proton.message.Message peeked = Proton.message();
        peeked.setHeader(peekHeader(source, reference));
        peeked.setProperties(source.getProperties());
        peeked.setApplicationProperties(source.getApplicationProperties());
        peeked.setFooter(source.getFooter());
        if (!omitMessageBody) {
            peeked.setBody(source.getBody());
        }

        MessageAnnotations sourceAnnotations = source.getMessageAnnotations();
        Map<Symbol, Object> annotations = sourceAnnotations == null
                ? new HashMap<>()
                : new HashMap<>(sourceAnnotations.getValue());
        annotations.put(SEQUENCE_NUMBER, reference.getMessageID());
        annotations.put(ENQUEUED_TIME, new Date(enqueuedTime(source)));
        if (scheduled) {
            annotations.put(MESSAGE_STATE, SCHEDULED_STATE);
        }
        peeked.setMessageAnnotations(new MessageAnnotations(annotations));

        int capacity = Math.max(1_024, source.getEncodeSize() + 256);
        while (true) {
            byte[] encoded = new byte[capacity];
            try {
                int length = peeked.encode(encoded, 0, encoded.length);
                if (length == encoded.length) {
                    return encoded;
                }
                byte[] exact = new byte[length];
                System.arraycopy(encoded, 0, exact, 0, length);
                return exact;
            } catch (BufferOverflowException e) {
                capacity = Math.multiplyExact(capacity, 2);
            }
        }
    }

    private static Header peekHeader(AMQPMessage source, MessageReference reference) {
        Header sourceHeader = source.getHeader();
        Header header = sourceHeader == null ? new Header() : new Header(sourceHeader);
        header.setDeliveryCount(UnsignedInteger.valueOf(reference.getDeliveryCount()));
        return header;
    }

    /**
     * The time the message became active: Azure reports a scheduled message as enqueued at its
     * scheduled enqueue time rather than when it was sent, matching ServiceBusMessageMetadataSupport.
     */
    private static long enqueuedTime(AMQPMessage source) {
        Long scheduledTime = source.getScheduledDeliveryTime();
        long sentTime = sentTime(source);
        return scheduledTime == null ? sentTime : Math.max(sentTime, scheduledTime);
    }

    private static long sentTime(AMQPMessage source) {
        Long ingressTimestamp = source.getIngressTimestamp();
        if (ingressTimestamp != null) {
            return ingressTimestamp;
        }
        long creationTime = source.getTimestamp();
        if (creationTime > 0) {
            return creationTime;
        }
        throw new IllegalStateException("Service Bus message is missing an ingress timestamp");
    }

    private void sendResponse(
            AMQPMessage request, int statusCode, String description, Map<String, Object> body)
            throws Exception {
        sendResponse(request, statusCode, description, null, body);
    }

    private void sendResponse(AMQPMessage request, int statusCode, String description, Symbol errorCondition,
                              Map<String, Object> body) throws Exception {
        Properties requestProperties = request.getProperties();
        if (requestProperties == null || requestProperties.getMessageId() == null) {
            throw new IllegalArgumentException("Management request is missing message-id");
        }

        Properties responseProperties = new Properties();
        responseProperties.setCorrelationId(requestProperties.getMessageId());
        Map<String, Object> applicationProperties = new HashMap<>();
        applicationProperties.put(STATUS_CODE, statusCode);
        applicationProperties.put(STATUS_DESCRIPTION, description);
        if (errorCondition != null) {
            applicationProperties.put(ERROR_CONDITION, errorCondition);
        }

        ActiveMQServer activeServer = requireServer();
        AMQPStandardMessage response = AMQPStandardMessage.createMessage(
                activeServer.getStorageManager().generateID(),
                0,
                null,
                null,
                responseProperties,
                null,
                null,
                applicationProperties,
                null,
                body.isEmpty() ? null : new AmqpValue(body));
        // Each client has its own subscription on the management address, and the stamp lets
        // only the requesting connection's subscription take the response.
        copyConnectionId(request, response);
        response.setAddress(request.getAddress());
        activeServer.getPostOffice().route(response, false);
    }

    /**
     * Copies the stamp of the request onto the response as a broker property. The subscription
     * filter reads a broker property, but the broker does not send it, so the client receives the
     * response without the stamp, as Azure sends it.
     */
    private static void copyConnectionId(AMQPMessage request, AMQPMessage response) {
        Object connectionId = request.getObjectProperty(CONNECTION_ID_PROPERTY);
        if (connectionId != null) {
            response.createExtraProperties()
                    .putSimpleStringProperty(CONNECTION_ID, SimpleString.of(connectionId.toString()));
        }
    }

    private ActiveMQServer requireServer() {
        ActiveMQServer activeServer = server;
        if (activeServer == null) {
            throw new IllegalStateException("Service Bus management plugin is not registered");
        }
        return activeServer;
    }

    private static String normalizeEntityPath(String entityPath) {
        String lowerCasePath = entityPath.toLowerCase(Locale.ROOT);
        String subscriptionSegment = "/subscriptions/";
        int subscriptionIndex = lowerCasePath.indexOf(subscriptionSegment);
        if (subscriptionIndex < 0) {
            return entityPath;
        }
        return entityPath.substring(0, subscriptionIndex)
                + "/Subscriptions/"
                + entityPath.substring(subscriptionIndex + subscriptionSegment.length());
    }
}
