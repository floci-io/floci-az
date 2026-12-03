package io.floci.az.services.iothub.mqtt;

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
 * <p>A message is accepted on the broker once the ingress has taken it, and released when the ingress throws, so
 * the broker offers it again. After a failure the consumer waits before it asks for more, so an ingress that keeps
 * failing does not spin. It reconnects when the broker drops the connection, as the Service Bus CBS responder does.
 * It never logs a payload.
 */
public class IotHubTelemetryConsumer {

    private static final Logger LOG = Logger.getLogger(IotHubTelemetryConsumer.class);
    private static final long RECONNECT_BACKOFF_MS = 2_000;
    static final int RETRY_DELAY_MS = 1_000;
    /**
     * One message at a time: the consumer and the broker share a host, so a round trip costs little, and an ingress
     * that fails is offered one message a second rather than a window of them as fast as they come back.
     */
    private static final int CREDIT = 1;
    /** The annotation Artemis stamps with the broker's receipt time when {@code enable-ingress-timestamp} is on. */
    static final Symbol INGRESS_TIME = Symbol.valueOf("x-opt-ingress-time");

    static final String DEVICE_ID_PROPERTY = "floci_iothub_device_id";
    static final String PROPERTIES_PROPERTY = "floci_iothub_properties";
    /** Must match {@code IotHubTelemetryPlugin.GENERATION_ID_PROPERTY}. */
    static final String GENERATION_ID_PROPERTY = "floci_iothub_generation_id";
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
     * The telemetry {@code message} carries, or empty when it names no device: only the broker's plugin stamps
     * one, so such a message did not come from a device.
     */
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
        return Optional.of(new IotHubTelemetry(hub, device, generation, body(message.getBody()), decoded.system(),
                application, enqueuedTime(message, now)));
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
                LOG.warnv("IoT hub {0}: dropped a telemetry message that could not be read or names no device",
                        hub.name());
                settle(delivery, receiver);
                return;
            }
            try {
                ingress.accept(telemetry.get());
            } catch (Exception e) {
                LOG.warnv("IoT hub {0}: the ingress refused a message from device {1}, offering it again: {2}",
                        hub.name(), telemetry.get().deviceId(), e.getMessage());
                // A failed delivery, unlike a release, counts towards the queue's max-delivery-attempts, so a
                // message the ingress always refuses is dropped in the end instead of holding up the hub's queue.
                Modified failed = new Modified();
                failed.setDeliveryFailed(true);
                delivery.disposition(failed);
                delivery.settle();
                event.getReactor().schedule(RETRY_DELAY_MS, new BaseHandler() {
                    @Override
                    public void onTimerTask(Event timer) {
                        receiver.flow(1);
                    }
                });
                return;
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
