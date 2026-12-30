package org.apache.activemq.artemis.protocol.amqp.proton;

import org.apache.activemq.artemis.api.core.Message;
import org.apache.activemq.artemis.api.core.SimpleString;
import org.apache.activemq.artemis.core.filter.impl.FilterImpl;
import org.apache.activemq.artemis.utils.collections.TypedProperties;
import org.apache.qpid.proton.Proton;
import org.apache.qpid.proton.amqp.messaging.AmqpValue;
import org.apache.qpid.proton.amqp.messaging.ApplicationProperties;
import org.junit.jupiter.api.Test;

import java.net.URLClassLoader;
import java.util.Arrays;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AmqpPropertyNameFilterTest {

    @Test
    void aFilterMatchesAPropertyNamedInAnotherCase() throws Exception {
        Map<String, Object> properties = Map.of("messageName", "OrderCreated");

        assertTrue(matches("MessageName = 'OrderCreated'", properties));
        assertTrue(matches("MESSAGENAME IS NOT NULL", properties));
        assertFalse(matches("MessageName = 'ordercreated'", properties));
        assertFalse(matches("MessageName IS NULL", properties));
    }

    @Test
    void aSystemPropertyIsNotReadFromAnApplicationProperty() throws Exception {
        Map<String, Object> properties = Map.of("jmstype", "red", "jmscorrelationid", "c1", "jmsxgroupid", "s1");

        assertFalse(matches("JMSType = 'red'", properties));
        assertFalse(matches("JMSCorrelationID = 'c1'", properties));
        assertFalse(matches("JMSXGroupID = 's1'", properties));
    }

    private static boolean matches(String selector, Map<String, Object> properties) throws Exception {
        org.apache.qpid.proton.message.Message sent = Proton.message();
        sent.setApplicationProperties(new ApplicationProperties(properties));
        sent.setBody(new AmqpValue("payload"));
        byte[] buffer = new byte[4096];
        int size = sent.encode(buffer, 0, buffer.length);

        try (URLClassLoader loader =
                     new AmqpStandardMessageReencodeTest.PatchedBrokerLoader(PatchJarLoader.open())) {
            Class<?> type = Class.forName(
                    "org.apache.activemq.artemis.protocol.amqp.broker.AMQPStandardMessage", true, loader);
            Message message = (Message) type.getConstructor(long.class, byte[].class, TypedProperties.class)
                    .newInstance(0L, Arrays.copyOf(buffer, size), null);
            return FilterImpl.createFilter(SimpleString.of(selector)).match(message);
        }
    }
}
