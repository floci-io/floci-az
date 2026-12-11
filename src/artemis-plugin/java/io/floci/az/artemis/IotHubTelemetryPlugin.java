package io.floci.az.artemis;

import org.apache.activemq.artemis.api.core.ActiveMQException;
import org.apache.activemq.artemis.api.core.ActiveMQSecurityException;
import org.apache.activemq.artemis.api.core.ICoreMessage;
import org.apache.activemq.artemis.api.core.Message;
import org.apache.activemq.artemis.api.core.QueueConfiguration;
import org.apache.activemq.artemis.api.core.RoutingType;
import org.apache.activemq.artemis.api.core.SimpleString;
import org.apache.activemq.artemis.core.persistence.OperationContext;
import org.apache.activemq.artemis.core.server.ActiveMQServer;
import org.apache.activemq.artemis.core.server.ServerSession;
import org.apache.activemq.artemis.core.server.plugin.ActiveMQServerPlugin;
import org.apache.activemq.artemis.core.transaction.Transaction;
import org.apache.activemq.artemis.spi.core.protocol.RemotingConnection;
import org.apache.activemq.artemis.spi.core.protocol.SessionCallback;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Binds an IoT Hub broker's MQTT clients to their own topics, and stamps each telemetry message with who sent it.
 *
 * <p>Each telemetry message is also stamped with an id of its own ({@link #MESSAGE_ID_PROPERTY}).
 *
 * <p>Only floci-az connects to the broker, and it proves it with the secret it wrote into this plugin's
 * {@code secret} property: an MQTT session's user name is {@code {secret}:{generationId}:{device user name}}, the
 * generation being that of the device floci-az authenticated, and the AMQP session
 * that reads the telemetry logs in (SASL PLAIN) as the secret. Any other session is refused, so a client that
 * reaches the broker's ports past floci-az cannot pose as a device.
 *
 * <p>floci-az has checked the device's token before the connection reaches the broker, and the device user name is
 * the one it checked, {@code {hub host}/{deviceId}/?api-version=...}. A device may publish only to
 * {@code devices/{deviceId}/messages/events/}, with or without a property bag after it, and subscribe only under
 * {@code devices/{deviceId}/messages/devicebound/}. A publish anywhere else is refused as unauthorized, which closes
 * an MQTT 3.1.1 connection without a PUBACK; a subscription anywhere else is refused with SUBACK {@code 0x80}.
 *
 * <p>The publish reaches floci-az through the divert from {@code devices.*.messages.events.#} to
 * {@code iothub.telemetry}, so it keeps the stamps set here: rewriting the address in {@code beforeSend} is lost, as
 * {@code ServerSessionImpl.send} puts the address back after the plugins have run. The property bag is stamped as
 * the device sent it, still URL-encoded; floci-az decodes it.
 */
public class IotHubTelemetryPlugin implements ActiveMQServerPlugin {

    /** The device that sent a telemetry message, as its connection was authenticated. */
    public static final String DEVICE_ID_PROPERTY = "floci_iothub_device_id";
    /** The property bag of the topic a telemetry message was published to, URL-encoded; empty when none. */
    public static final String PROPERTIES_PROPERTY = "floci_iothub_properties";
    /**
     * The {@code generationId} of the device that sent a telemetry message when its connection was authenticated, so
     * a message still queued when the device is deleted and created again keeps the generation that sent it.
     */
    public static final String GENERATION_ID_PROPERTY = "floci_iothub_generation_id";

    /**
     * floci-az's identity of a telemetry message, a random UUID stamped when the broker takes the publish. It stays
     * with the message when the broker offers it again, so a destination can write it idempotently.
     */
    public static final String MESSAGE_ID_PROPERTY = "floci_iothub_message_id";

    /** The plugin property that holds the broker's secret. */
    public static final String SECRET_PROPERTY = "secret";

    static final String MQTT_PROTOCOL = "MQTT";
    static final String AMQP_PROTOCOL = "AMQP";
    private static final String TELEMETRY_QUEUE = "iothub.telemetry";
    /** IoT Hub's limit on a device-to-cloud message, body and properties together: 256 KB. */
    public static final int MAX_MESSAGE_BYTES = 256 * 1024;

    private static volatile ActiveMQServer server;

    private volatile String secret;

    /** The broker this plugin is registered with, which IotHubPacketInterceptor looks queues up in. */
    static ActiveMQServer server() {
        return server;
    }

    @Override
    public void registered(ActiveMQServer registeredWith) {
        server = registeredWith;
    }

    @Override
    public void init(Map<String, String> properties) {
        String configured = properties == null ? null : properties.get(SECRET_PROPERTY);
        secret = configured == null || configured.isEmpty() ? null : configured;
    }

    /** Refuses a session that does not carry the broker's secret: one that did not come through floci-az. */
    @Override
    public void beforeCreateSession(String name, String username, int minLargeMessageSize,
                                    RemotingConnection connection, boolean autoCommitSends, boolean autoCommitAcks,
                                    boolean preAcknowledge, boolean xa, String defaultAddress,
                                    SessionCallback callback, boolean autoCreateQueues, OperationContext context,
                                    Map<SimpleString, RoutingType> prefixes) throws ActiveMQException {
        if (connection == null) {
            return;
        }
        String protocol = connection.getProtocolName();
        boolean allowed = switch (protocol == null ? "" : protocol) {
            case MQTT_PROTOCOL -> deviceUserName(username) != null;
            case AMQP_PROTOCOL -> secret != null && username != null && same(username, secret);
            default -> false;
        };
        if (!allowed) {
            throw new ActiveMQSecurityException("Connect through floci-az");
        }
    }

    /**
     * The device user name of an MQTT session's user name {@code {secret}:{generationId}:{device user name}}, or null.
     */
    String deviceUserName(String username) {
        int generationEnd = generationEnd(username);
        return generationEnd < 0 ? null : username.substring(generationEnd + 1);
    }

    /** The device generation of an MQTT session's user name, or null. */
    String generationOf(String username) {
        int generationEnd = generationEnd(username);
        return generationEnd < 0 ? null : username.substring(username.indexOf(':') + 1, generationEnd);
    }

    /** Where the generation of a user name with the right secret ends (its second colon), or -1. */
    private int generationEnd(String username) {
        if (secret == null || username == null) {
            return -1;
        }
        int colon = username.indexOf(':');
        if (colon < 0 || !same(username.substring(0, colon), secret)) {
            return -1;
        }
        int end = username.indexOf(':', colon + 1);
        return end > colon + 1 ? end : -1;
    }

    private static boolean same(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public void beforeSend(ServerSession session, Transaction tx, Message message, boolean direct,
                           boolean noAutoCreateQueue) throws ActiveMQException {
        if (session == null || session.getRemotingConnection() == null
                || !MQTT_PROTOCOL.equals(session.getRemotingConnection().getProtocolName())) {
            return;
        }
        String deviceId = deviceOf(deviceUserName(session.getUsername()));
        String bag = deviceId == null ? null : propertyBag(message.getAddress(), deviceId);
        if (bag == null) {
            throw new ActiveMQSecurityException("A device may publish only to its own telemetry topic");
        }
        if (size(message, bag) > MAX_MESSAGE_BYTES) {
            // Refused as a publish to a forbidden topic is: an MQTT 3.1.1 device is disconnected without an
            // acknowledgement, so it knows the message was not taken.
            throw new ActiveMQSecurityException("A device-to-cloud message may be at most 256 KB");
        }
        message.putStringProperty(DEVICE_ID_PROPERTY, deviceId);
        message.putStringProperty(GENERATION_ID_PROPERTY, generationOf(session.getUsername()));
        message.putStringProperty(PROPERTIES_PROPERTY, bag);
        message.putStringProperty(MESSAGE_ID_PROPERTY, UUID.randomUUID().toString());
    }

    /** The size IoT Hub's limit counts: the body and the properties the topic carries. */
    private static long size(Message message, String bag) {
        long body = message instanceof ICoreMessage core ? core.getBodyBufferSize() : 0;
        return body + bag.getBytes(StandardCharsets.UTF_8).length;
    }

    /**
     * Refuses a queue for an MQTT subscription outside the subscriber's own {@code devicebound} topics. MQTT names a
     * subscription's queue {@code {clientId}.{address}}, and floci-az has checked that the client ID is the device
     * ID, so the queue's name tells whose subscription it is.
     */
    @Override
    public void beforeCreateQueue(QueueConfiguration queueConfiguration) throws ActiveMQException {
        String name = queueConfiguration.getName() == null ? "" : queueConfiguration.getName().toString();
        String address = queueConfiguration.getAddress() == null ? "" : queueConfiguration.getAddress().toString();
        if (internal(name, address)) {
            return;
        }
        if (!ownSubscription(name, address)) {
            throw new ActiveMQSecurityException("A device may subscribe only to its own cloud-to-device topic");
        }
    }

    /**
     * The broker's own queues and floci-az's telemetry queue, each named as its address. No device makes such a
     * queue: an MQTT subscription's queue is named {@code {clientId}.{address}}, and IotHubPacketInterceptor
     * disconnects a subscription to an existing anycast address, the one kind of address MQTT names a queue after.
     */
    private static boolean internal(String name, String address) {
        return name.equals(address)
                && (name.equals(TELEMETRY_QUEUE) || name.startsWith("$sys.") || name.startsWith("activemq."));
    }

    /** Whether {@code name} is the queue of a device's subscription under its own {@code devicebound} topic. */
    static boolean ownSubscription(String name, String address) {
        List<String> words = words(address);
        return words.size() >= 5
                && words.get(0).equals("devices")
                && words.get(2).equals("messages")
                && words.get(3).equals("devicebound")
                && name.equals(words.get(1) + "." + address);
    }

    /** The device ID of an MQTT user name {@code {host}/{deviceId}/?api-version=...}, or null. */
    static String deviceOf(String username) {
        if (username == null) {
            return null;
        }
        int first = username.indexOf('/');
        if (first < 0) {
            return null;
        }
        int second = username.indexOf('/', first + 1);
        String deviceId = second < 0 ? username.substring(first + 1) : username.substring(first + 1, second);
        return deviceId.isEmpty() ? null : deviceId;
    }

    /**
     * The property bag of a publish to {@code devices/{deviceId}/messages/events/{bag}}: empty when the topic ends
     * at {@code events} or {@code events/}, null when the topic is not the device's telemetry topic.
     *
     * @param coreAddress the address Artemis made of the MQTT topic: {@code /} became {@code .}, and each
     *                    {@code .}, {@code *}, {@code #} and {@code \} of the topic is escaped with {@code \}
     */
    static String propertyBag(String coreAddress, String deviceId) {
        if (coreAddress == null) {
            return null;
        }
        List<String> words = words(coreAddress);
        if (words.size() < 4 || !words.get(0).equals("devices") || !words.get(1).equals(deviceId)
                || !words.get(2).equals("messages") || !words.get(3).equals("events")) {
            return null;
        }
        // A bag holds no "/" of its own, as the device URL-encodes its values; one that does is joined back.
        return String.join("/", words.subList(4, words.size()));
    }

    /** The words of a core address, split at each unescaped {@code .}, with each escaped character unescaped. */
    static List<String> words(String coreAddress) {
        List<String> words = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        for (int i = 0; i < coreAddress.length(); i++) {
            char c = coreAddress.charAt(i);
            if (c == '\\' && i + 1 < coreAddress.length()) {
                // Artemis escapes each character of a topic that is special in a core address: the delimiter, the
                // wildcards and the backslash itself (".", "*", "#", "\\").
                word.append(coreAddress.charAt(i + 1));
                i++;
            } else if (c == '.') {
                words.add(word.toString());
                word.setLength(0);
            } else {
                word.append(c);
            }
        }
        words.add(word.toString());
        return words;
    }
}
