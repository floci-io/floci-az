package io.floci.az.services.servicebus;

import org.apache.activemq.artemis.api.core.Message;
import org.apache.activemq.artemis.api.core.SimpleString;
import org.apache.activemq.artemis.core.server.ServerSession;
import org.apache.activemq.artemis.core.server.plugin.ActiveMQServerPlugin;
import org.apache.activemq.artemis.protocol.amqp.broker.AMQPStandardMessage;
import org.apache.qpid.proton.Proton;
import org.apache.qpid.proton.amqp.messaging.AmqpValue;
import org.apache.qpid.proton.amqp.messaging.ApplicationProperties;
import org.junit.jupiter.api.Test;

import java.net.URL;
import java.net.URLClassLoader;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;

class ServiceBusPropertyNamePluginTest {

    @Test
    void namesThatDifferOnlyByCaseBecomeOneProperty() throws Exception {
        Map<String, Object> sent = new LinkedHashMap<>();
        sent.put("Test", "v1");
        sent.put("other", 7);
        sent.put("tesT", "v2");
        sent.put("TEST", "v3");

        AMQPStandardMessage message = send(sent);

        Message received = message.copy(2);
        assertEquals(Set.of(SimpleString.of("Test"), SimpleString.of("other")), received.getPropertyNames());
        assertEquals("v3", received.getObjectProperty("Test"));
        assertEquals(7, received.getObjectProperty("other"));
        assertEquals(List.of("Test", "other"),
                List.copyOf(message.getApplicationProperties().getValue().keySet()));
    }

    @Test
    void namesThatDifferByMoreThanCaseAreKept() throws Exception {
        AMQPStandardMessage message = send(Map.of("Test", "v1", "Tests", "v2"));

        assertEquals(Set.of(SimpleString.of("Test"), SimpleString.of("Tests")), message.getPropertyNames());
    }

    private AMQPStandardMessage send(Map<String, Object> properties) throws Exception {
        org.apache.qpid.proton.message.Message sent = Proton.message();
        sent.setApplicationProperties(new ApplicationProperties(properties));
        sent.setBody(new AmqpValue("payload"));
        byte[] buffer = new byte[4096];
        int size = sent.encode(buffer, 0, buffer.length);
        AMQPStandardMessage message = new AMQPStandardMessage(0, Arrays.copyOf(buffer, size), null);

        URL jar = getClass().getResource(ServiceBusNamespaceManager.ARTEMIS_EXTENSION_RESOURCE);
        assertNotNull(jar, "Jar not found: " + ServiceBusNamespaceManager.ARTEMIS_EXTENSION_RESOURCE
                + "; the build writes it, so run the build");
        try (URLClassLoader loader = new URLClassLoader(new URL[]{jar}, getClass().getClassLoader())) {
            Class<?> type = Class.forName("io.floci.az.artemis.ServiceBusPropertyNamePlugin", true, loader);
            ActiveMQServerPlugin plugin = (ActiveMQServerPlugin) type.getDeclaredConstructor().newInstance();
            plugin.beforeSend(mock(ServerSession.class), null, message, false, false);
        }
        return message;
    }
}
