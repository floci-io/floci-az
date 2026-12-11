package io.floci.az.services.iothub.mqtt;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The broker settings the spike showed MQTT telemetry depends on. */
@DisplayName("IoT Hub: the broker.xml of a hub's broker")
class IotHubBrokerConfigGeneratorTest {

    private static Document broker() throws Exception {
        String xml = new IotHubBrokerConfigGenerator().generate("hub1", 4096, "s3cret");
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(false);
        return factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }

    private static String text(Document doc, String tag) {
        return doc.getElementsByTagName(tag).item(0).getTextContent().trim();
    }

    private static Element setting(Document doc, String match) {
        NodeList settings = doc.getElementsByTagName("address-setting");
        for (int i = 0; i < settings.getLength(); i++) {
            Element setting = (Element) settings.item(i);
            if (match.equals(setting.getAttribute("match"))) {
                return setting;
            }
        }
        throw new AssertionError("no address-setting for " + match);
    }

    private static String child(Element parent, String tag) {
        return parent.getElementsByTagName(tag).item(0).getTextContent().trim();
    }

    @Test
    void telemetryIsDivertedToOneBoundedQueue() throws Exception {
        Document doc = broker();
        Element divert = (Element) doc.getElementsByTagName("divert").item(0);
        assertEquals("devices.*.messages.events.#", child(divert, "address"));
        assertEquals("iothub.telemetry", child(divert, "forwarding-address"));
        assertEquals("true", child(divert, "exclusive"));

        Element queue = setting(doc, "iothub.telemetry");
        assertEquals("4096", child(queue, "max-size-bytes"));
        assertEquals("FAIL", child(queue, "address-full-policy"));
        assertEquals("30", child(queue, "max-delivery-attempts"), "a message the ingress always refuses is dropped");
        assertEquals("true", child(setting(doc, "devices.#"), "enable-ingress-timestamp"),
                "the enqueued time is the broker's receipt of the publish");
    }

    @Test
    void noAddressIsCreatedPerTopicButCloudToDeviceSubscriptionsGetOne() throws Exception {
        Document doc = broker();
        assertEquals("false", child(setting(doc, "devices.#"), "auto-create-addresses"));
        assertEquals("true", child(setting(doc, "devices.*.messages.devicebound.#"), "auto-create-addresses"));
    }

    @Test
    void usesTheNioJournalSoTheBrokerStartsWhereNativeAioIsRefused() throws Exception {
        assertEquals("NIO", text(broker(), "journal-type"));
    }

    @Test
    void aNearlyFullDiskDoesNotDisconnectDevicesAndThePluginIsLoaded() throws Exception {
        Document doc = broker();
        assertEquals("-1", text(doc, "max-disk-usage"));
        assertEquals(IotHubBrokerConfigGenerator.PLUGIN_CLASS,
                ((Element) doc.getElementsByTagName("broker-plugin").item(0)).getAttribute("class-name"));
        assertTrue(text(doc, "acceptors").contains("protocols=MQTT"));
        assertEquals(IotHubBrokerConfigGenerator.PACKET_INTERCEPTOR_CLASS,
                text(doc, "remoting-incoming-interceptors"));
    }

    @Test
    void thePluginHoldsTheSecretAndFlociAzLogsInWithIt() throws Exception {
        Document doc = broker();
        Element property = (Element) ((Element) doc.getElementsByTagName("broker-plugin").item(0))
                .getElementsByTagName("property").item(0);
        assertEquals("secret", property.getAttribute("key"));
        assertEquals("s3cret", property.getAttribute("value"));
        assertTrue(text(doc, "acceptors").contains("protocols=AMQP;saslMechanisms=PLAIN"));
    }

    @Test
    void theLoggersThatPrintPayloadsAndSecretsAreOff() {
        assertTrue(IotHubBrokerConfigGenerator.LOG4J2_PROPERTIES
                .contains("logger.mqtt.name = org.apache.activemq.artemis.core.protocol.mqtt"));
        assertTrue(IotHubBrokerConfigGenerator.LOG4J2_PROPERTIES.contains("logger.mqtt.level = OFF"));
        assertTrue(IotHubBrokerConfigGenerator.LOG4J2_PROPERTIES
                .contains("logger.audit.name = org.apache.activemq.audit\nlogger.audit.level = OFF"),
                "the audit loggers print user names, which hold the broker's secret");
    }
}
