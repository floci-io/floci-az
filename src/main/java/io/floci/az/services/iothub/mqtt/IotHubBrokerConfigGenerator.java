package io.floci.az.services.iothub.mqtt;

import io.floci.core.xml.XmlBuilder;
import jakarta.enterprise.context.ApplicationScoped;

/**
 * Generates the {@code broker.xml} of a hub's Artemis broker.
 *
 * <p>Devices publish over MQTT to {@code devices/{id}/messages/events/{bag}}, which Artemis maps to the address
 * {@code devices.{id}.messages.events.{bag}}. An exclusive divert forwards every such publish to the one durable
 * queue {@code iothub.telemetry}, which floci-az reads over AMQP. No address is created per topic: auto-creation
 * is off under {@code devices.}, and the divert matches without one. Cloud-to-device subscriptions are the
 * exception, as a subscription needs its address.
 *
 * <p>A QoS 1 PUBACK is sent once the message is in the journal. The queue is bounded with
 * {@code address-full-policy=FAIL}, so a device publishing into a full backlog is disconnected without a PUBACK.
 */
@ApplicationScoped
public class IotHubBrokerConfigGenerator {

    /** The plaintext MQTT acceptor. Only floci-az's front door reaches it. */
    public static final int MQTT_PORT = 1883;
    /** The AMQP acceptor floci-az reads the telemetry queue from. */
    public static final int AMQP_PORT = 5672;
    public static final String TELEMETRY_QUEUE = "iothub.telemetry";
    /** How many times floci-az is offered a telemetry message before the broker drops it. */
    static final int MAX_DELIVERY_ATTEMPTS = 30;
    /**
     * How long the broker holds a telemetry message floci-az refused before offering it again. The broker delays
     * that message alone: the consumer goes on with the rest of the queue meanwhile.
     */
    static final long REDELIVERY_DELAY_MS = 1_000;

    static final String PLUGIN_CLASS = "io.floci.az.artemis.IotHubTelemetryPlugin";
    /** Stops a subscription that would read a queue the device did not make; the plugin checks the rest. */
    static final String PACKET_INTERCEPTOR_CLASS = "io.floci.az.artemis.IotHubPacketInterceptor";
    static final String TELEMETRY_TOPICS = "devices.*.messages.events.#";

    /**
     * Logging for the broker: the defaults, except that the MQTT protocol's logger is off, as it logs a publish it
     * could not route at ERROR with the whole packet, payload included, and the audit loggers are off, as they log
     * each session's user name, which holds the broker's secret.
     */
    public static final String LOG4J2_PROPERTIES = """
            rootLogger.level = INFO
            rootLogger.appenderRef.console.ref = console
            appender.console.type = Console
            appender.console.name = console
            appender.console.layout.type = PatternLayout
            appender.console.layout.pattern = %d %-5level [%logger] %msg%n
            logger.mqtt.name = org.apache.activemq.artemis.core.protocol.mqtt
            logger.mqtt.level = OFF
            logger.audit.name = org.apache.activemq.audit
            logger.audit.level = OFF
            """;

    /**
     * @param hubName         the hub, which names the broker
     * @param maxPendingBytes how many bytes of telemetry the queue holds before a publish is refused
     * @param secret          what floci-az's sessions carry, so the plugin refuses every other client
     */
    public String generate(String hubName, long maxPendingBytes, String secret) {
        XmlBuilder xml = new XmlBuilder()
            .start("configuration", "urn:activemq")
              .start("core", "urn:activemq:core")
                .elem("name", "floci-az-iothub-" + hubName)
                .elem("persistence-enabled", true)
                .elem("security-enabled", false)
                // Native AIO fails where the runtime refuses io_getevents (Podman), and Artemis does not fall back.
                .elem("journal-type", "NIO")
                // MQTT has no flow control, so a broker that blocks producers on a nearly full disk disconnects
                // every device instead; the backlog is bounded by the queue's size instead.
                .elem("max-disk-usage", -1)
                .start("acceptors")
                  .startAttr("acceptor", "name", "mqtt")
                    .raw("tcp://0.0.0.0:" + MQTT_PORT + "?protocols=MQTT")
                  .end("acceptor")
                  .startAttr("acceptor", "name", "amqp")
                    // floci-az logs in as the broker's secret, which the plugin checks: security is off, so
                    // Artemis itself accepts any PLAIN login.
                    .raw("tcp://0.0.0.0:" + AMQP_PORT + "?protocols=AMQP;saslMechanisms=PLAIN")
                  .end("acceptor")
                .end("acceptors")
                .start("broker-plugins")
                  .startAttr("broker-plugin", "class-name", PLUGIN_CLASS)
                    .selfClose("property", "key", "secret", "value", secret)
                  .end("broker-plugin")
                .end("broker-plugins")
                .start("remoting-incoming-interceptors")
                  .elem("class-name", PACKET_INTERCEPTOR_CLASS)
                .end("remoting-incoming-interceptors")
                .start("address-settings")
                  // The most specific match wins: a device's own cloud-to-device subscription gets its address.
                  .startAttr("address-setting", "match", "devices.*.messages.devicebound.#")
                    .elem("auto-create-addresses", true)
                    .elem("auto-create-queues", true)
                  .end("address-setting")
                  .startAttr("address-setting", "match", "devices.#")
                    .elem("auto-create-addresses", false)
                    .elem("auto-create-queues", false)
                    // Stamps when the broker took the publish (x-opt-ingress-time over AMQP), which the divert's
                    // copy keeps: the message's enqueued time, which a backlog or a redelivery must not move. The
                    // broker stamps by the address a publish arrives on, not the queue it is diverted to.
                    .elem("enable-ingress-timestamp", true)
                  .end("address-setting")
                  .startAttr("address-setting", "match", TELEMETRY_QUEUE)
                    .elem("max-size-bytes", maxPendingBytes)
                    .elem("address-full-policy", "FAIL")
                    // A message the ingress refused is offered again a second later, while the rest of the queue
                    // goes on; after this many tries it is dropped (with a broker WARN).
                    .elem("redelivery-delay", REDELIVERY_DELAY_MS)
                    .elem("max-delivery-attempts", MAX_DELIVERY_ATTEMPTS)
                    .elem("auto-create-addresses", false)
                    .elem("auto-create-queues", false)
                  .end("address-setting")
                .end("address-settings")
                .start("diverts")
                  .startAttr("divert", "name", "telemetry")
                    .elem("address", TELEMETRY_TOPICS)
                    .elem("forwarding-address", TELEMETRY_QUEUE)
                    .elem("exclusive", true)
                  .end("divert")
                .end("diverts")
                .start("addresses")
                  .startAttr("address", "name", TELEMETRY_QUEUE)
                    .start("anycast")
                      .startAttr("queue", "name", TELEMETRY_QUEUE)
                        .elem("durable", true)
                      .end("queue")
                    .end("anycast")
                  .end("address")
                .end("addresses")
              .end("core")
            .end("configuration");
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"no\"?>\n" + xml.build();
    }
}
