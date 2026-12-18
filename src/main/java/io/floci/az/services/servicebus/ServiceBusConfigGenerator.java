package io.floci.az.services.servicebus;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AmqpManagementReply;
import io.floci.az.core.XmlBuilder;
import io.floci.az.services.eventhub.ArtemisTlsGenerator;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Map;

/**
 * Generates Artemis broker.xml for a Service Bus namespace.
 *
 * Unlike Event Hubs, entity topology is NOT pre-configured — queues and topics are
 * provisioned dynamically via Jolokia when the management API creates them.
 * Only the AMQP acceptors, the pre-declared DLQ address and the address settings of the queues
 * already known from the topology file are in the static config.
 */
@ApplicationScoped
public class ServiceBusConfigGenerator {

    static final int AMQP_INTERNAL_PORT = 5672;
    static final int AMQPS_INTERNAL_PORT = 5671;
    /** The CBS node: the address clients send requests to and receive replies on. */
    private static final String CBS_ADDRESS = "$cbs";
    /** The queue the CBS responder reads the requests from. */
    private static final String CBS_INTERCEPT_ADDRESS = "$cbs-intercept";
    /** The queue the management plugin forwards subscription rule requests to. */
    static final String RULE_INTERCEPT_ADDRESS = "$rules-intercept";

    private final EmulatorConfig config;

    @Inject
    public ServiceBusConfigGenerator(EmulatorConfig config) {
        this.config = config;
    }

    /**
     * @param maxDeliveryCounts max delivery count of each queue (or subscription queue, named
     *                          {@code {topic}/Subscriptions/{sub}}) known before the broker starts.
     *                          Artemis re-checks every existing queue each time an address setting
     *                          is added to a running broker, so a large topology is declared here.
     */
    public String generate(String namespaceName, Map<String, Integer> maxDeliveryCounts) {
        int maxDelivery = config.services().serviceBus().maxDeliveryCount();
        XmlBuilder xml = new XmlBuilder()
            .start("configuration", "urn:activemq")
              .start("core", "urn:activemq:core")
                .elem("name", "floci-az-servicebus-" + namespaceName)
                .elem("security-enabled", false)
                // Native AIO fails where the runtime refuses io_getevents (Podman), and Artemis does not fall back.
                .elem("journal-type", "NIO")
                .start("acceptors")
                  .startAttr("acceptor", "name", "amqp")
                    .raw("tcp://0.0.0.0:" + AMQP_INTERNAL_PORT
                        + "?protocols=AMQP;anycastPrefix=/"
                        + ";saslMechanisms=MSSBCBS,ANONYMOUS,PLAIN")
                  .end("acceptor")
                  .startAttr("acceptor", "name", "amqps")
                    .raw("tcp://0.0.0.0:" + AMQPS_INTERNAL_PORT + "?protocols=AMQP"
                        + ";anycastPrefix=/"
                        + ";sslEnabled=true"
                        + ";keyStorePath=/var/lib/artemis-instance/etc-override/artemis.p12"
                        + ";keyStorePassword=" + ArtemisTlsGenerator.KEYSTORE_PASSWORD
                        + ";keyStoreType=PKCS12"
                        + ";needClientAuth=false"
                        + ";saslMechanisms=MSSBCBS,ANONYMOUS,PLAIN")
                  .end("acceptor")
                .end("acceptors")
                .start("broker-plugins")
                  .startAttr("broker-plugin", "class-name",
                          "io.floci.az.artemis.ServiceBusDuplicateDetectionPlugin")
                  .end("broker-plugin")
                  .startAttr("broker-plugin", "class-name",
                          "io.floci.az.artemis.ServiceBusExpiryPlugin")
                  .end("broker-plugin")
                  .startAttr("broker-plugin", "class-name",
                          "io.floci.az.artemis.ServiceBusDeadLetterPlugin")
                  .end("broker-plugin")
                  .startAttr("broker-plugin", "class-name",
                          "io.floci.az.artemis.ServiceBusManagementPlugin")
                  .end("broker-plugin")
                  .startAttr("broker-plugin", "class-name",
                          "org.apache.activemq.artemis.protocol.amqp.proton.ServiceBusDeferralSupport")
                  .end("broker-plugin")
                .end("broker-plugins")
                .start("address-settings")
                  .startAttr("address-setting", "match", "#")
                    .elem("max-delivery-attempts", maxDelivery)
                    .elem("dead-letter-address", "DLQ")
                    .elem("auto-create-queues", false)
                    .elem("auto-create-addresses", false)
                    .elem("enable-ingress-timestamp", true)
                  .end("address-setting")
                  // A message gets its enqueued time from the ingress timestamp, which Artemis
                  // adds as an annotation when a client or a responder sends it. A CBS reply is
                  // sent by the responder, and Azure sends no annotation on it, so the CBS node
                  // has no ingress timestamp. Every other setting comes from "#". The replies on
                  // an entity management node are built by the broker and routed without a send,
                  // so they never get one.
                  .startAttr("address-setting", "match", CBS_ADDRESS)
                    .elem("enable-ingress-timestamp", false)
                  .end("address-setting")
                  .startAttr("address-setting", "match", CBS_INTERCEPT_ADDRESS)
                    .elem("enable-ingress-timestamp", false)
                  .end("address-setting")
                  .startAttr("address-setting", "match", RULE_INTERCEPT_ADDRESS)
                    .elem("enable-ingress-timestamp", false)
                  .end("address-setting");
        maxDeliveryCounts.forEach((queueName, maxDeliveryCount) -> xml
                  .startAttr("address-setting", "match", queueName)
                    .elem("max-delivery-attempts", maxDeliveryCount)
                    .elem("dead-letter-address",
                            queueName + ServiceBusNamespaceManager.DEAD_LETTER_QUEUE_SUFFIX)
                  .end("address-setting"));
        xml
                .end("address-settings")
                .start("diverts")
                  .startAttr("divert", "name", "cbs-request-intercept")
                    .elem("address", CBS_ADDRESS)
                    .elem("forwarding-address", CBS_INTERCEPT_ADDRESS)
                    .selfClose("filter", "string", AmqpManagementReply.REQUEST_FILTER)
                    .elem("exclusive", true)
                  .end("divert")
                .end("diverts")
                .start("addresses")
                  .startAttr("address", "name", "DLQ")
                    .start("anycast")
                      .selfClose("queue", "name", "DLQ")
                    .end("anycast")
                  .end("address")
                  .startAttr("address", "name", CBS_ADDRESS)
                    .selfClose("multicast")
                  .end("address")
                  .startAttr("address", "name", CBS_INTERCEPT_ADDRESS)
                    .start("anycast")
                      .selfClose("queue", "name", CBS_INTERCEPT_ADDRESS)
                    .end("anycast")
                  .end("address")
                  .startAttr("address", "name", RULE_INTERCEPT_ADDRESS)
                    .start("anycast")
                      .selfClose("queue", "name", RULE_INTERCEPT_ADDRESS)
                    .end("anycast")
                  .end("address")
                .end("addresses")
              .end("core")
            .end("configuration");
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"no\"?>\n" + xml.build();
    }
}
