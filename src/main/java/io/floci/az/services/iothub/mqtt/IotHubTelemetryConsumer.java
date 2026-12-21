package io.floci.az.services.iothub.mqtt;

import io.floci.az.services.iothub.IotHubIngress;
import io.floci.az.services.iothub.IotHubRef;
import io.floci.az.services.iothub.IotHubTelemetry;
import org.apache.qpid.proton.Proton;
import org.apache.qpid.proton.amqp.Binary;
import org.apache.qpid.proton.amqp.Symbol;
import org.apache.qpid.proton.amqp.messaging.Accepted;
import org.apache.qpid.proton.amqp.messaging.AmqpValue;
import org.apache.qpid.proton.amqp.messaging.ApplicationProperties;
import org.apache.qpid.proton.amqp.messaging.Data;
import org.apache.qpid.proton.amqp.messaging.MessageAnnotations;
import org.apache.qpid.proton.amqp.messaging.Modified;
import org.apache.qpid.proton.amqp.messaging.Section;
import org.apache.qpid.proton.amqp.messaging.Source;
import org.apache.qpid.proton.engine.BaseHandler;
import org.apache.qpid.proton.engine.Connection;
import org.apache.qpid.proton.engine.Delivery;
import org.apache.qpid.proton.engine.Event;
import org.apache.qpid.proton.engine.Receiver;
import org.apache.qpid.proton.engine.Sasl;
import org.apache.qpid.proton.engine.Session;
import org.apache.qpid.proton.message.Message;
import org.apache.qpid.proton.reactor.Reactor;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Reads a hub's {@code iothub.telemetry} queue over AMQP and hands each message to the {@link IotHubIngress}.
 *
 * <p>A message is accepted on the broker once the ingress has taken it. When the ingress throws, the message is
 * marked as a failed delivery: the broker offers it again after its {@code redelivery-delay}, and drops it after
 * {@code max-delivery-attempts}, while the consumer goes on with the next messages. One failing message, or one
 * failing endpoint, therefore does not hold up the hub's other messages.
 *
 * <p>It reconnects when the broker drops the connection, as the Service Bus CBS responder does. It never logs a
 * payload.
 */
public class IotHubTelemetryConsumer {

    private static final Logger LOG = Logger.getLogger(IotHubTelemetryConsumer.class);
    private static final long RECONNECT_BACKOFF_MS = 2_000;
    /**
     * How many messages the broker may send ahead of the ones the ingress has taken: they are handed over one at a
     * time on the reactor thread, and each settled message asks for one more. The broker's backlog stays the
     * backpressure. A refused message waits out its redelivery delay on the broker, not here, so the window keeps
     * the hub's other messages moving.
     */
    private static final int CREDIT = 16;
    /** The annotation Artemis stamps with the broker's receipt time when {@code enable-ingress-timestamp} is on. */
    static final Symbol INGRESS_TIME = Symbol.valueOf("x-opt-ingress-time");

    // The properties the broker plugin stamps. The plugin is built apart from floci-az, so they are spelled in both;
    // IotHubTelemetryPluginTest checks that they match.
    static final String DEVICE_ID_PROPERTY = "floci_iothub_device_id";
    static final String PROPERTIES_PROPERTY = "floci_iothub_properties";
    static final String GENERATION_ID_PROPERTY = "floci_iothub_generation_id";
    static final String MESSAGE_ID_PROPERTY = "floci_iothub_message_id";
    static final String RETAIN_PROPERTY = "mqtt.message.retain";
    /** What IoT Hub adds to a message a device published with RETAIN set; it keeps no retained message. */
    static final String RETAIN_APPLICATION_PROPERTY = "mqtt-retain";

    private final IotHubRef hub;
    private final String host;
    private final int port;
    private final IotHubIngress ingress;
    /** The broker's secret, which this consumer logs in as; the broker refuses AMQP sessions without it. */
    private final String secret;
    private volatile boolean running;
    private volatile Reactor currentReactor;
    private Thread thread;

    public IotHubTelemetryConsumer(IotHubRef hub, String host, int port, String secret, IotHubIngress ingress) {
        this.hub = hub;
        this.host = host;
        this.port = port;
        this.secret = secret;
        this.ingress = ingress;
    }

    public void start() {
        running = true;
        thread = new Thread(this::run, "iothub-telemetry-" + hub.name());
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running = false;
        Reactor reactor = currentReactor;
        if (reactor != null) {
            reactor.wakeup();
            reactor.stop();
        }
        if (thread != null) {
            thread.interrupt();
        }
    }

    private void run() {
        while (running) {
            Reactor reactor = null;
            try {
                reactor = Proton.reactor(new Handler());
                currentReactor = reactor;
                reactor.run();
            } catch (Exception e) {
                if (running) {
                    LOG.debugv("IoT hub {0}: telemetry consumer reconnecting: {1}", hub.name(), e.getMessage());
                }
            } finally {
                currentReactor = null;
                if (reactor != null) {
                    try {
                        reactor.free();
                    } catch (Exception e) {
                        LOG.debugv("IoT hub {0}: could not free the telemetry reactor: {1}", hub.name(),
                                e.getMessage());
                    }
                }
            }
            // Outside the catch, as in ServiceBusCbsResponder: the reactor also returns normally when the broker
            // is unreachable, and a loop without the pause would open reactors, and file descriptors, unchecked.
            if (running) {
                try {
                    Thread.sleep(RECONNECT_BACKOFF_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /**
     * The telemetry the {@code read} bytes of {@code encoded} hold, or nothing when they are not a message floci-az
     * can read: the broker's own conversion makes them, so this guards against a bug rather than a device.
     */
    static Optional<IotHubTelemetry> read(IotHubRef hub, byte[] encoded, int read, Instant now) {
        if (read <= 0 || read > encoded.length) {
            return Optional.empty();
        }
        try {
            Message message = Message.Factory.create();
            message.decode(encoded, 0, read);
            return telemetry(hub, message, now);
        } catch (RuntimeException e) {
            LOG.debugv("IoT hub {0}: a telemetry message could not be decoded: {1}", hub.name(), e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * The telemetry {@code message} carries, or empty when it names no device or carries no id: only the broker's
     * plugin stamps them, so such a message did not come from a device.
     */
    static Optional<IotHubTelemetry> telemetry(IotHubRef hub, Message message, Instant now) {
        Map<String, Object> properties = new HashMap<>();
        ApplicationProperties sent = message.getApplicationProperties();
        if (sent != null && sent.getValue() != null) {
            sent.getValue().forEach((key, value) -> properties.put(String.valueOf(key), value));
        }
        Object deviceId = properties.get(DEVICE_ID_PROPERTY);
        if (!(deviceId instanceof String device) || device.isEmpty()) {
            return Optional.empty();
        }
        Object bag = properties.get(PROPERTIES_PROPERTY);
        IotHubPropertyBag decoded = IotHubPropertyBag.parse(bag instanceof String text ? text : "");
        Map<String, String> application = new LinkedHashMap<>(decoded.application());
        if (Boolean.TRUE.equals(properties.get(RETAIN_PROPERTY))) {
            application.put(RETAIN_APPLICATION_PROPERTY, "true");
        }
        String generation = properties.get(GENERATION_ID_PROPERTY) instanceof String text && !text.isEmpty()
                ? text : null;
        if (!(properties.get(MESSAGE_ID_PROPERTY) instanceof String id) || id.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new IotHubTelemetry(hub, device, generation, body(message.getBody()), decoded.system(),
                application, enqueuedTime(message, now), id));
    }

    /**
     * When the broker took the message, from the ingress timestamp it stamps on the telemetry queue; {@code now} for a
     * message without one, such as one enqueued before the broker stamped them.
     */
    private static Instant enqueuedTime(Message message, Instant now) {
        MessageAnnotations annotations = message.getMessageAnnotations();
        Object stamped = annotations == null || annotations.getValue() == null ? null
                : annotations.getValue().get(INGRESS_TIME);
        return stamped instanceof Long millis && millis > 0 ? Instant.ofEpochMilli(millis) : now;
    }

    private static byte[] body(Section body) {
        if (body instanceof Data data && data.getValue() != null) {
            return copy(data.getValue());
        }
        if (body instanceof AmqpValue value) {
            if (value.getValue() instanceof Binary binary) {
                return copy(binary);
            }
            if (value.getValue() instanceof String text) {
                return text.getBytes(StandardCharsets.UTF_8);
            }
        }
        return new byte[0];
    }

    private static byte[] copy(Binary binary) {
        byte[] bytes = new byte[binary.getLength()];
        System.arraycopy(binary.getArray(), binary.getArrayOffset(), bytes, 0, binary.getLength());
        return bytes;
    }

    private final class Handler extends BaseHandler {

        /**
         * How many messages the ingress has refused since it last took one. Only the first of a run is logged at
         * WARN: with a backlog, each refused message comes back every second, and a WARN for each would flood the
         * log. Read and written on the reactor thread only.
         */
        private long refusals;

        @Override
        public void onReactorInit(Event event) {
            Connection connection = event.getReactor().connectionToHost(host, port, this);
            connection.setContainer("floci-az-iothub-telemetry-" + hub.name());
            connection.open();
            Session session = connection.session();
            session.open();
            Receiver receiver = session.receiver("iothub-telemetry");
            Source source = new Source();
            source.setAddress(IotHubBrokerConfigGenerator.TELEMETRY_QUEUE);
            receiver.setSource(source);
            receiver.open();
            receiver.flow(CREDIT);
        }

        @Override
        public void onConnectionBound(Event event) {
            Sasl sasl = event.getTransport().sasl();
            sasl.plain(secret, secret);
        }

        @Override
        public void onDelivery(Event event) {
            Delivery delivery = event.getDelivery();
            if (!(delivery.getLink() instanceof Receiver receiver) || !delivery.isReadable() || delivery.isPartial()) {
                return;
            }
            byte[] encoded = new byte[Math.max(delivery.pending(), 0)];
            int read = receiver.recv(encoded, 0, encoded.length);
            receiver.advance();
            Optional<IotHubTelemetry> telemetry = read(hub, encoded, read, Instant.now());
            if (telemetry.isEmpty()) {
                // Settled here rather than left to the reconnect: an unsettled message would be redelivered after
                // it, fail the same way, and keep the consumer reconnecting.
                LOG.warnv("IoT hub {0}: dropped a telemetry message that could not be read, or names no device or id",
                        hub.name());
                settle(delivery, receiver);
                return;
            }
            try {
                ingress.accept(telemetry.get());
            } catch (Exception e) {
                if (refusals++ == 0) {
                    LOG.warnv("IoT hub {0}: the ingress refused a message from device {1}, offering it again; further"
                            + " refusals are logged at DEBUG until a message is taken: {2}", hub.name(),
                            telemetry.get().deviceId(), e.getMessage());
                } else {
                    LOG.debugv("IoT hub {0}: the ingress refused a message from device {1}, offering it again: {2}",
                            hub.name(), telemetry.get().deviceId(), e.getMessage());
                }
                // A failed delivery, unlike a release, counts towards the queue's max-delivery-attempts, so a
                // message the ingress always refuses is dropped in the end instead of holding up the hub's queue.
                Modified failed = new Modified();
                failed.setDeliveryFailed(true);
                delivery.disposition(failed);
                delivery.settle();
                receiver.flow(1);
                return;
            }
            if (refusals > 0) {
                LOG.infov("IoT hub {0}: the ingress takes messages again, after {1} refusals", hub.name(), refusals);
                refusals = 0;
            }
            settle(delivery, receiver);
        }

        private void settle(Delivery delivery, Receiver receiver) {
            delivery.disposition(Accepted.getInstance());
            delivery.settle();
            receiver.flow(1);
        }

        @Override
        public void onTransportError(Event event) {
            LOG.debugv("IoT hub {0}: telemetry consumer transport error", hub.name());
            event.getConnection().close();
            event.getReactor().stop();
        }

        @Override
        public void onConnectionRemoteClose(Event event) {
            event.getConnection().close();
            event.getConnection().free();
            event.getReactor().stop();
        }

        @Override
        public void onSessionRemoteClose(Event event) {
            event.getSession().close();
        }

        @Override
        public void onLinkRemoteClose(Event event) {
            event.getLink().close();
        }
    }
}
