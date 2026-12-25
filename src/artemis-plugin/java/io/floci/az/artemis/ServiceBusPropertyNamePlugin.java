package io.floci.az.artemis;

import org.apache.activemq.artemis.api.core.Message;
import org.apache.activemq.artemis.api.core.SimpleString;
import org.apache.activemq.artemis.core.server.ServerSession;
import org.apache.activemq.artemis.core.server.plugin.ActiveMQServerPlugin;
import org.apache.activemq.artemis.core.transaction.Transaction;
import org.apache.activemq.artemis.protocol.amqp.broker.AMQPMessage;

import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

public final class ServiceBusPropertyNamePlugin implements ActiveMQServerPlugin {

    @Override
    public void beforeSend(ServerSession session, Transaction tx, Message message,
                           boolean direct, boolean noAutoCreateQueue) {
        collapse(message);
    }

    static void collapse(Message message) {
        if (!(message instanceof AMQPMessage amqp) || !hasNamesDifferingByCase(amqp.getPropertyNames())) {
            return;
        }
        TreeMap<String, String> firstNames = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (String name : amqp.getApplicationProperties().getValue().keySet()) {
            String first = firstNames.putIfAbsent(name, name);
            if (first != null) {
                amqp.putObjectProperty(first, amqp.removeProperty(name));
            }
        }
        amqp.reencode();
    }

    private static boolean hasNamesDifferingByCase(Set<SimpleString> names) {
        Set<String> seen = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (SimpleString name : names) {
            if (!seen.add(name.toString())) {
                return true;
            }
        }
        return false;
    }
}
