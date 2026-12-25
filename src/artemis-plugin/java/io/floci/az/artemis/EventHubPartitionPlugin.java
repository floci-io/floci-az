package io.floci.az.artemis;

import org.apache.activemq.artemis.api.core.ActiveMQExceptionType;
import org.apache.activemq.artemis.api.core.Message;
import org.apache.activemq.artemis.api.core.SimpleString;
import org.apache.activemq.artemis.core.io.IOCallback;
import org.apache.activemq.artemis.core.postoffice.RoutingStatus;
import org.apache.activemq.artemis.core.server.ActiveMQServer;
import org.apache.activemq.artemis.core.server.ServerSession;
import org.apache.activemq.artemis.core.server.plugin.ActiveMQServerPlugin;
import org.apache.activemq.artemis.core.transaction.Transaction;
import org.apache.activemq.artemis.protocol.amqp.broker.AMQPMessage;
import org.apache.activemq.artemis.protocol.amqp.exceptions.ActiveMQAMQPException;
import org.apache.activemq.artemis.utils.collections.TypedProperties;
import org.apache.qpid.proton.amqp.Symbol;

import javax.management.JMException;
import java.time.Duration;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Assigns each event an Event Hubs partition as it is routed.
 *
 * <p>Artemis has no notion of partitions, so the emulated ones are ordinary queues selected by a
 * filter. This plugin supplies what that filter matches on: it stamps {@value #PARTITION_PROPERTY}
 * with the partition the message belongs to, and the generated broker.xml gives each partition a
 * divert filtered on that value. A message therefore reaches exactly one partition per consumer
 * group — every group sees the whole stream, each event in one partition of it.
 *
 * <p>Assignment follows the Event Hubs rules, in order of precedence:
 * <ol>
 *   <li>an explicitly addressed partition id, honoured as given;</li>
 *   <li>a partition key, hashed so the same key always lands in the same partition;</li>
 *   <li>neither — round-robin across the hub's partitions.</li>
 * </ol>
 *
 * <p>The hash is {@link String#hashCode()}, which the Java language specification pins, so the
 * mapping is stable across runs and JVMs. It deliberately does not reproduce Azure's own hash:
 * that is undocumented, and client code depends on the guarantee (same key, same partition;
 * ordering within a partition) rather than on which index a key lands in.
 *
 * <p>A partition's events enter its queues in the order of their sequence numbers, as Event Hubs
 * delivers them. The number is given in {@code beforeSend}, but the broker adds the event to the
 * partition queues later: when it routes the event, or, for a durable event, once the journal has
 * stored it. Two sends to one partition that overlap could therefore enter it in the other order,
 * and a reader would see the sequence number go back. So a send to a partition waits for the
 * partition's turn before it takes a number, and gives the turn back only once its event is in the
 * partition queues. Sends to other partitions and other hubs do not wait.
 *
 * <p>The wait is bounded. A send that does not get its turn in time fails with
 * {@code com.microsoft:server-busy}, the condition Azure sends when it cannot take a send now, and
 * the client retries it. The failed send takes no sequence number, so the partition's sequence has
 * no gap and its events stay in order.
 */
public final class EventHubPartitionPlugin implements ActiveMQServerPlugin, EventHubPartitionPluginMBean {

    /** The MBean floci-az changes the hubs through. */
    public static final String OBJECT_NAME = "io.floci.az.artemis:type=EventHubPartitions";

    /** Property the generated partition diverts filter on. */
    public static final String PARTITION_PROPERTY = "floci_partition";
    /** Set by senders that pin a message to a partition, and echoed back to consumers. */
    private static final String PARTITION_ID_ANNOTATION = "x-opt-partition-id";
    /** Set by senders that supply a partition key. */
    private static final String PARTITION_KEY_ANNOTATION = "x-opt-partition-key";
    /** Stream position, as consumers read it back. */
    private static final String OFFSET_ANNOTATION = "x-opt-offset";
    private static final String SEQUENCE_NUMBER_ANNOTATION = "x-opt-sequence-number";
    private static final String ENQUEUED_TIME_ANNOTATION = "x-opt-enqueued-time";
    /**
     * Stream position, as a start-position selector matches it. The names are duplicated in
     * {@code EventHubFilterSupport}, which rewrites the selectors onto them: that class patches
     * the AMQP protocol jar and this one is a broker plugin, so neither can see the other's
     * constants.
     */
    private static final String OFFSET_PROPERTY = "floci_offset";
    private static final String SEQUENCE_NUMBER_PROPERTY = "floci_sequence_number";
    static final String ENQUEUED_TIME_PROPERTY = "floci_enqueued_time";
    /** Segment a producer address carries when the caller pinned a partition. */
    private static final String PARTITIONS_SEGMENT = "/Partitions/";
    /** Plugin property: "eh1:4,eh2:2". */
    private static final String ENTITIES_PROPERTY = "entities";
    /**
     * How long a send waits for its partition's turn. A turn is held for one routing, and for a
     * durable event one journal write, so a wait this long means the broker's threads are all
     * busy. The send then fails, so that the broker does not stop and no event is out of order.
     */
    private static final Duration TURN_TIMEOUT = Duration.ofSeconds(10);
    /** Azure's condition for a request it cannot take now. Every Azure SDK retries it. */
    private static final Symbol SERVER_BUSY = Symbol.valueOf("com.microsoft:server-busy");

    private static final System.Logger LOG =
            System.getLogger(EventHubPartitionPlugin.class.getName());

    private final Map<String, Integer> partitionCounts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> roundRobin = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, PartitionStream> streams = new ConcurrentHashMap<>();
    /** The turn the send on this thread holds, from {@code beforeSend} to {@code afterSend}. */
    private final ThreadLocal<Semaphore> turnHeld = new ThreadLocal<>();
    private final Duration turnTimeout;
    private volatile ActiveMQServer server;

    public EventHubPartitionPlugin() {
        this(TURN_TIMEOUT);
    }

    /** A plugin whose sends wait {@code turnTimeout} for their partition's turn. */
    EventHubPartitionPlugin(Duration turnTimeout) {
        this.turnTimeout = turnTimeout;
    }

    /**
     * One partition's stream: the sequence number of its next event, and the turn a send holds
     * from taking that number until its event is in the partition queues.
     */
    private record PartitionStream(AtomicLong nextSequence, Semaphore turn) {
        PartitionStream() {
            this(new AtomicLong(), new Semaphore(1, true));
        }
    }

    @Override
    public void init(Map<String, String> properties) {
        String entities = properties.get(ENTITIES_PROPERTY);
        if (entities != null && !entities.isBlank()) {
            configure(entities);
        }
    }

    @Override
    public void configure(String entities) {
        for (String token : entities.split(",")) {
            String[] parts = token.trim().split(":", 2);
            if (parts.length != 2 || parts[0].isBlank()) {
                continue;
            }
            try {
                partitionCounts.put(parts[0].trim(), Integer.parseInt(parts[1].trim()));
            } catch (NumberFormatException e) {
                LOG.log(System.Logger.Level.WARNING,
                        "Ignoring malformed partition count in '" + token + "'");
            }
        }
    }

    @Override
    public void remove(String hub) {
        // From here on no send takes a number: one that already waits for a turn finds the hub gone when it gets it.
        partitionCounts.remove(hub);
        long deadline = System.nanoTime() + turnTimeout.toNanos();
        // A send to a namespace-carrying address counts under that address, whose last segment is the hub.
        for (String key : streams.keySet()) {
            if (names(key.substring(0, key.lastIndexOf('#')), hub)) {
                forget(key, deadline);
            }
        }
        roundRobin.keySet().removeIf(address -> names(address, hub));
    }

    /**
     * Drops a partition's stream once the send that holds its turn is done, so that no event numbered in it can enter
     * the partition of a hub created again under the name.
     */
    private void forget(String key, long deadline) {
        PartitionStream stream = streams.get(key);
        if (stream == null) {
            return;
        }
        try {
            if (!stream.turn().tryAcquire(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                throw new IllegalStateException("A send to " + key + " did not finish within "
                        + turnTimeout.toMillis() + " ms");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while a send to " + key + " finished", e);
        }
        streams.remove(key, stream);
        stream.turn().release();
    }

    private static boolean names(String address, String hub) {
        return address.equals(hub) || address.endsWith("/" + hub);
    }

    @Override
    public void registered(ActiveMQServer registeredWith) {
        server = registeredWith;
        PluginMBeans.register(registeredWith, this, OBJECT_NAME);
    }

    @Override
    public void unregistered(ActiveMQServer registeredWith) {
        try {
            PluginMBeans.unregister(registeredWith, OBJECT_NAME);
        } catch (JMException e) {
            LOG.log(System.Logger.Level.WARNING, "Could not unregister " + OBJECT_NAME + " during broker shutdown", e);
        }
    }

    /**
     * Stamps the partition before the message is routed.
     *
     * <p>It has to be {@code beforeSend} rather than the more obvious {@code beforeMessageRoute}.
     * Despite the name, {@code beforeMessageRoute} fires inside {@code PostOfficeImpl.route}
     * <em>after</em> the bindings have already been resolved — diverts and their filters are
     * evaluated in {@code simpleRoute} further up, so a property set there is too late to steer
     * routing and the partition diverts never match. {@code beforeSend} runs in
     * {@code ServerSessionImpl.doSend} before {@code postOffice.route} is called at all.
     */
    @Override
    public void beforeSend(ServerSession session, Transaction tx, Message message,
                           boolean direct, boolean noAutoCreateQueue) throws ActiveMQAMQPException {
        String address = message.getAddress();
        // Again when the hub was removed while the send waited for its turn: it may be back with other partitions.
        while (address != null && namesAHub(address) && !stamp(message, address)) {
            LOG.log(System.Logger.Level.DEBUG, "The hub of " + address + " changed while a send waited for its turn");
        }
    }

    /** Gives the message a partition and its next number; false when the hub was removed before its turn came. */
    private boolean stamp(Message message, String address) throws ActiveMQAMQPException {
        String hub = hubOf(address);
        int partitionCount = partitionCounts.getOrDefault(hub, 1);
        // A partition named in the address outranks everything: the caller pinned it, and the
        // address is how the Java SDK says so. Otherwise pick by id, key or round-robin. Even a
        // single-partition hub is stamped, because its divert filters on this like any other.
        int pinnedByAddress = partitionInAddress(address);
        int partition = pinnedByAddress >= 0 && pinnedByAddress < partitionCount ? pinnedByAddress
                : partitionCount <= 1 ? 0
                : choosePartition(message, hub, partitionCount);
        // Keyed by the hub, not the address: a send pinned to {hub}/Partitions/{id} and one to
        // {hub} land in the same partition queue, so they have to draw from the same counter or
        // consumers would see the offset go backwards.
        String key = hub + "#" + partition;
        PartitionStream stream = streams.computeIfAbsent(key, k -> new PartitionStream());
        takeTurn(stream.turn(), hub, partition);
        if (streams.get(key) != stream || !namesAHub(address)) {
            turnHeld.remove();
            stream.turn().release();
            return false;
        }
        // Stamped as a string, and compared as one by the generated divert filters.
        putBrokerProperty(message, PARTITION_PROPERTY, Integer.toString(partition));
        stampStreamPosition(message, partition, stream.nextSequence().getAndIncrement());
        // An AMQP message is sent from its encoded form, so the annotations set here reach the
        // consumer only once the message is encoded again.
        message.reencode();
        return true;
    }

    /**
     * Gives the partition's turn back once the event is in the partition queues.
     *
     * <p>Routing does not always add the event to the queues at once. It asks the storage manager
     * to add it once the session's pending operations are complete: at once if there are none,
     * otherwise later, for example after the journal has stored a durable event. The storage
     * manager runs the callbacks of a session in the order they were registered, and routing
     * registered its callback before this one, so the turn passes on only after the event is in
     * the queues. When the event entered the queues during routing, the callback runs at once.
     */
    @Override
    public void afterSend(ServerSession session, Transaction tx, Message message, boolean direct,
                          boolean noAutoCreateQueue, RoutingStatus result) {
        Semaphore turn = turnHeld.get();
        if (turn == null) {
            return;
        }
        turnHeld.remove();
        ActiveMQServer registeredWith = server;
        if (registeredWith == null) {
            turn.release();
            return;
        }
        registeredWith.getStorageManager().afterCompleteOperations(new IOCallback() {
            @Override
            public void done() {
                turn.release();
            }

            @Override
            public void onError(int errorCode, String errorMessage) {
                turn.release();
            }
        });
    }

    /** A send that failed adds nothing to the partition, so its turn passes on at once. */
    @Override
    public void onSendException(ServerSession session, Transaction tx, Message message, boolean direct,
                                boolean noAutoCreateQueue, Exception e) {
        Semaphore turn = turnHeld.get();
        if (turn != null) {
            turnHeld.remove();
            turn.release();
        }
    }

    /**
     * Waits for the partition's turn, or fails the send.
     *
     * <p>The broker does not call {@code afterSend} or {@code onSendException} for a send whose
     * {@code beforeSend} failed, so a failed send must hold no turn and must not have taken a number.
     * The broker rejects the event with the exception's condition (see {@code AmqpSendRejection}).
     */
    private void takeTurn(Semaphore turn, String hub, int partition) throws ActiveMQAMQPException {
        try {
            if (turn.tryAcquire(turnTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
                turnHeld.set(turn);
                return;
            }
            throw serverBusy("Partition " + partition + " of " + hub + " is busy: the send waited "
                    + turnTimeout.toMillis() + " ms for its turn. Retry the send.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw serverBusy("Partition " + partition + " of " + hub + " is busy: the send was interrupted"
                    + " while it waited for its turn. Retry the send.");
        }
    }

    private static ActiveMQAMQPException serverBusy(String message) {
        return new ActiveMQAMQPException(SERVER_BUSY, message, ActiveMQExceptionType.GENERIC_EXCEPTION);
    }

    /**
     * Stamps the message's position in its partition's stream, twice over.
     *
     * <p>The annotations are what a consumer reads back: the SDKs take the offset and sequence
     * number of the last event they handled from {@code x-opt-offset} and
     * {@code x-opt-sequence-number}, and store them as the checkpoint they later resume from.
     *
     * <p>The broker properties are what the broker matches a resume point against. A start
     * position reaches Artemis as a selector over those same annotations, which the AMQP patch
     * rewrites onto these names: hyphens are not legal in a selector identifier, and Artemis
     * compares a number to a quoted constant only under a thread-local flag, so a parseable
     * selector needs both an underscored name and a numeric value to match.
     *
     * <p>Offsets and sequence numbers are the same counter here: Artemis keeps neither, and a
     * consumer only needs them to be monotonic per partition for a resume point to mean anything.
     */
    private static void stampStreamPosition(Message message, int partition, long sequence) {
        long enqueuedTime = System.currentTimeMillis();

        message.setAnnotation(SimpleString.of(PARTITION_ID_ANNOTATION), Integer.toString(partition));
        message.setAnnotation(SimpleString.of(OFFSET_ANNOTATION), Long.toString(sequence));
        message.setAnnotation(SimpleString.of(SEQUENCE_NUMBER_ANNOTATION), sequence);
        message.setAnnotation(SimpleString.of(ENQUEUED_TIME_ANNOTATION), new Date(enqueuedTime));

        putBrokerProperty(message, OFFSET_PROPERTY, sequence);
        putBrokerProperty(message, SEQUENCE_NUMBER_PROPERTY, sequence);
        putBrokerProperty(message, ENQUEUED_TIME_PROPERTY, enqueuedTime);
    }

    /**
     * Sets a property that only the broker reads: the partition diverts and the start-position
     * selectors filter on it. It is a broker property of the AMQP message (its extra properties),
     * which Artemis looks a selector's property up in after the application properties, and which
     * the broker does not send. Azure sends no such property, so the client receives the event
     * without it.
     *
     * <p>A client property of the same name is removed: a filter reads the application properties
     * first, so it would decide the partition and the stream position in place of the plugin.
     */
    private static void putBrokerProperty(Message message, String name, Object value) {
        if (!(message instanceof AMQPMessage event)) {
            // Only AMQP reaches this broker. A message of another protocol keeps the property where
            // the plugin has always put it.
            message.putObjectProperty(name, value);
            return;
        }
        event.removeProperty(name);
        TypedProperties.setObjectProperty(SimpleString.of(name), value, event.createExtraProperties());
    }

    private int choosePartition(Message message, String hub, int partitionCount) {
        Object pinned = addressingHint(message, PARTITION_ID_ANNOTATION);
        if (pinned != null) {
            try {
                int id = Integer.parseInt(pinned.toString().trim());
                if (id >= 0 && id < partitionCount) {
                    return id;
                }
                LOG.log(System.Logger.Level.WARNING,
                        "Partition id " + id + " is outside 0.." + (partitionCount - 1)
                        + " for " + hub + "; falling back to the partition key");
            } catch (NumberFormatException e) {
                LOG.log(System.Logger.Level.WARNING,
                        "Ignoring non-numeric partition id '" + pinned + "' on " + hub);
            }
        }

        Object key = addressingHint(message, PARTITION_KEY_ANNOTATION);
        if (key != null) {
            return Math.floorMod(key.toString().hashCode(), partitionCount);
        }

        return Math.floorMod(
                roundRobin.computeIfAbsent(hub, a -> new AtomicInteger()).getAndIncrement(),
                partitionCount);
    }

    /**
     * Reads a sender's partition id or key, wherever the client put it.
     *
     * The Azure SDKs send both as message annotations, and an annotation is not an application
     * property: {@code getObjectProperty} looks only at the latter, so reading it alone loses
     * every partition key and quietly round-robins instead. Some clients do set an application
     * property of the same name, so that stays as the fallback.
     */
    private static Object addressingHint(Message message, String name) {
        Object annotation = message.getAnnotation(SimpleString.of(name));
        return annotation != null ? annotation : message.getObjectProperty(name);
    }

    /**
     * True if {@code address} names one of this broker's hubs, in any form a producer sends to:
     * {@code {hub}}, {@code {hub}/Partitions/{id}}, and the namespace-carrying {@code {namespace}/{hub}}
     * and {@code amqp://{host}/{namespace}/{hub}}.
     *
     * <p>Only an event belongs to a partition. The broker also routes the CBS and management
     * requests and replies ({@code $cbs}, {@code $management} and their intercept addresses), and a
     * partition stamp on one of those is a property and annotations Azure never sends. The hubs are
     * the ones the broker config names in the {@value #ENTITIES_PROPERTY} property, the list it
     * declares their addresses from, so the check needs no list of addresses to skip.
     */
    private boolean namesAHub(String address) {
        String hub = hubOf(address);
        return partitionCounts.containsKey(hub.substring(hub.lastIndexOf('/') + 1));
    }

    /** The partition a {@code {hub}/Partitions/{id}} address pins, or -1 if it pins none. */
    private static int partitionInAddress(String address) {
        int marker = address.lastIndexOf(PARTITIONS_SEGMENT);
        if (marker < 0 || marker + PARTITIONS_SEGMENT.length() >= address.length()) {
            return -1;
        }
        try {
            return Integer.parseInt(address.substring(marker + PARTITIONS_SEGMENT.length()));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * The hub an address names, whether or not it pins a partition.
     *
     * The AMQP layer has already reduced the address to a path, so the hub is the whole of it
     * minus a trailing {@code /Partitions/{id}}.
     */
    private static String hubOf(String address) {
        int marker = address.lastIndexOf(PARTITIONS_SEGMENT);
        return partitionInAddress(address) >= 0 ? address.substring(0, marker) : address;
    }
}
