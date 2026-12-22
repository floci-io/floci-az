package io.floci.az.services.servicebus;

import org.apache.activemq.artemis.api.core.QueueConfiguration;
import org.apache.activemq.artemis.api.core.RoutingType;
import org.apache.activemq.artemis.api.core.SimpleString;
import org.apache.activemq.artemis.core.config.impl.ConfigurationImpl;
import org.apache.activemq.artemis.core.server.ActiveMQServer;
import org.apache.activemq.artemis.core.server.ActiveMQServers;
import org.apache.activemq.artemis.core.server.JournalType;
import org.apache.activemq.artemis.core.server.plugin.ActiveMQServerPlugin;
import org.apache.activemq.artemis.spi.core.protocol.ProtocolManagerFactory;
import org.apache.qpid.proton.Proton;
import org.apache.qpid.proton.amqp.Binary;
import org.apache.qpid.proton.amqp.Symbol;
import org.apache.qpid.proton.amqp.messaging.Accepted;
import org.apache.qpid.proton.amqp.messaging.AmqpValue;
import org.apache.qpid.proton.amqp.messaging.ApplicationProperties;
import org.apache.qpid.proton.amqp.messaging.Data;
import org.apache.qpid.proton.amqp.messaging.Source;
import org.apache.qpid.proton.amqp.messaging.Target;
import org.apache.qpid.proton.amqp.transaction.Coordinator;
import org.apache.qpid.proton.amqp.transaction.Declare;
import org.apache.qpid.proton.amqp.transaction.Declared;
import org.apache.qpid.proton.amqp.transaction.Discharge;
import org.apache.qpid.proton.amqp.transaction.TransactionalState;
import org.apache.qpid.proton.engine.Connection;
import org.apache.qpid.proton.engine.Delivery;
import org.apache.qpid.proton.engine.Receiver;
import org.apache.qpid.proton.engine.Sender;
import org.apache.qpid.proton.engine.Session;
import org.apache.qpid.proton.engine.Transport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServiceBusPropertyNameBrokerTest {

    private static final int BATCH_FORMAT = (int) 0x80013700L;

    @TempDir
    Path data;

    private PatchedLoader loader;
    private ActiveMQServer server;
    private Socket socket;
    private Transport transport;
    private Session session;
    private int tags;

    @BeforeEach
    void startBroker() throws Exception {
        loader = new PatchedLoader(new URL[]{
                resource(ServiceBusNamespaceManager.ARTEMIS_AMQP_PATCH_RESOURCE),
                resource(ServiceBusNamespaceManager.ARTEMIS_EXTENSION_RESOURCE)});
        ConfigurationImpl configuration = new ConfigurationImpl();
        configuration.setSecurityEnabled(false);
        configuration.setJMXManagementEnabled(false);
        configuration.setJournalType(JournalType.NIO);
        configuration.setJournalDirectory(data.resolve("journal").toString());
        configuration.setBindingsDirectory(data.resolve("bindings").toString());
        configuration.setLargeMessagesDirectory(data.resolve("large").toString());
        configuration.setPagingDirectory(data.resolve("paging").toString());
        configuration.addAcceptorConfiguration("amqp", "tcp://127.0.0.1:0?protocols=AMQP");
        configuration.registerBrokerPlugin((ActiveMQServerPlugin)
                create("io.floci.az.artemis.ServiceBusPropertyNamePlugin"));
        server = ActiveMQServers.newActiveMQServer(configuration);
        server.addProtocolManagerFactory((ProtocolManagerFactory)
                create("org.apache.activemq.artemis.protocol.amqp.broker.ProtonProtocolManagerFactory"));
        server.start();
        queue("first", "Test = 'v1'");
        queue("last", "TEST = 'v2'");
        connect();
    }

    @AfterEach
    void stopBroker() throws Exception {
        if (socket != null) {
            socket.close();
        }
        if (server != null) {
            server.stop();
        }
        loader.close();
    }

    @Test
    void filtersSeeTheOneValueTheReceiverGets() throws Exception {
        Sender sender = sender(new Target());
        send(sender, 0, encode("payload"), null);

        assertOnlyTheLastValueIsRoutedAndDelivered();
    }

    @Test
    void filtersSeeTheOneValueOfALargeMessage() throws Exception {
        Sender sender = sender(new Target());
        send(sender, 0, encode("x".repeat(300_000)), null);

        assertOnlyTheLastValueIsRoutedAndDelivered();
    }

    @Test
    void filtersSeeTheOneValueOfABatchedMessage() throws Exception {
        Sender sender = sender(new Target());
        org.apache.qpid.proton.message.Message envelope = Proton.message();
        envelope.setBody(new Data(new Binary(encode("payload"))));
        send(sender, BATCH_FORMAT, bytes(envelope), null);

        assertOnlyTheLastValueIsRoutedAndDelivered();
    }

    @Test
    void filtersSeeTheOneValueOfATransactedMessage() throws Exception {
        Sender coordinator = sender(new Coordinator());
        Sender sender = sender(new Target());
        Declared declared = assertInstanceOf(Declared.class,
                send(coordinator, 0, control(new Declare()), null).getRemoteState());
        TransactionalState state = new TransactionalState();
        state.setTxnId(declared.getTxnId());
        send(sender, 0, encode("payload"), state);
        Discharge discharge = new Discharge();
        discharge.setTxnId(declared.getTxnId());
        discharge.setFail(false);
        assertInstanceOf(Accepted.class, send(coordinator, 0, control(discharge), null).getRemoteState());

        assertOnlyTheLastValueIsRoutedAndDelivered();
    }

    private void assertOnlyTheLastValueIsRoutedAndDelivered() throws Exception {
        assertEquals(0, server.locateQueue(SimpleString.of("first")).getMessageCount(),
                "a filter on the replaced value must not match");
        assertEquals(1, server.locateQueue(SimpleString.of("last")).getMessageCount(),
                "a filter on the delivered value must match");
        assertEquals(Map.of("Test", "v2"), receive("orders::last").getApplicationProperties().getValue());
    }

    private void queue(String name, String filter) throws Exception {
        server.createQueue(QueueConfiguration.of(name)
                .setAddress("orders")
                .setRoutingType(RoutingType.MULTICAST)
                .setFilterString(filter));
    }

    private static byte[] encode(String body) {
        org.apache.qpid.proton.message.Message message = Proton.message();
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("Test", "v1");
        properties.put("tesT", "v2");
        message.setApplicationProperties(new ApplicationProperties(properties));
        message.setBody(new AmqpValue(body));
        return bytes(message);
    }

    private static byte[] control(Object body) {
        org.apache.qpid.proton.message.Message message = Proton.message();
        message.setBody(new AmqpValue(body));
        return bytes(message);
    }

    private static byte[] bytes(org.apache.qpid.proton.message.Message message) {
        byte[] buffer = new byte[400_000];
        int size = message.encode(buffer, 0, buffer.length);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.write(buffer, 0, size);
        return bytes.toByteArray();
    }

    private void connect() throws Exception {
        socket = new Socket("127.0.0.1",
                server.getRemotingService().getAcceptor("amqp").getActualPort());
        socket.setSoTimeout(10_000);
        transport = Proton.transport();
        Connection connection = Proton.connection();
        transport.bind(connection);
        connection.open();
        session = connection.session();
        session.open();
    }

    private Sender sender(org.apache.qpid.proton.amqp.transport.Target target) throws IOException {
        Sender sender = session.sender("sender-" + tags++);
        if (target instanceof Target queueTarget) {
            queueTarget.setAddress("orders");
        } else {
            ((Coordinator) target).setCapabilities(Symbol.valueOf("amqp:local-transactions"));
        }
        sender.setSource(new Source());
        sender.setTarget(target);
        sender.open();
        pump(() -> sender.getCredit() > 0);
        return sender;
    }

    private Delivery send(Sender sender, int format, byte[] payload,
                          TransactionalState state) throws IOException {
        Delivery delivery = sender.delivery(Integer.toString(tags++).getBytes());
        delivery.setMessageFormat(format);
        if (state != null) {
            delivery.disposition(state);
        }
        sender.send(payload, 0, payload.length);
        sender.advance();
        pump(() -> delivery.getRemoteState() != null);
        assertTrue(delivery.getRemoteState() instanceof Accepted
                        || delivery.getRemoteState() instanceof Declared
                        || delivery.getRemoteState() instanceof TransactionalState,
                () -> "Send refused: " + delivery.getRemoteState());
        return delivery;
    }

    private org.apache.qpid.proton.message.Message receive(String address) throws IOException {
        Receiver receiver = session.receiver("receiver-" + tags++);
        Source source = new Source();
        source.setAddress(address);
        receiver.setSource(source);
        receiver.setTarget(new Target());
        receiver.open();
        receiver.flow(1);
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        byte[] chunk = new byte[65_536];
        pump(() -> {
            Delivery delivery = receiver.current();
            if (delivery == null) {
                return false;
            }
            for (int read = receiver.recv(chunk, 0, chunk.length); read > 0;
                 read = receiver.recv(chunk, 0, chunk.length)) {
                payload.write(chunk, 0, read);
            }
            return !delivery.isPartial();
        });
        org.apache.qpid.proton.message.Message message = Proton.message();
        message.decode(payload.toByteArray(), 0, payload.size());
        return message;
    }

    private void pump(BooleanSupplier done) throws IOException {
        byte[] input = new byte[65_536];
        while (true) {
            for (int pending = transport.pending(); pending > 0; pending = transport.pending()) {
                ByteBuffer head = transport.head();
                byte[] output = new byte[head.remaining()];
                head.get(output);
                socket.getOutputStream().write(output);
                transport.pop(output.length);
            }
            if (done.getAsBoolean()) {
                return;
            }
            int read = socket.getInputStream().read(input, 0, Math.min(input.length, transport.capacity()));
            if (read < 0) {
                throw new IOException("The broker closed the connection");
            }
            transport.tail().put(input, 0, read);
            transport.process();
        }
    }

    private Object create(String className) throws Exception {
        return Class.forName(className, true, loader).getDeclaredConstructor().newInstance();
    }

    private URL resource(String name) {
        URL url = getClass().getResource(name);
        assertTrue(url != null, () -> "Jar not found: " + name + "; the build writes it, so run the build");
        return url;
    }

    private static final class PatchedLoader extends URLClassLoader {
        private static final List<String> PATCHED_PACKAGES =
                List.of("org.apache.activemq.artemis.protocol.amqp.", "io.floci.az.artemis.");

        PatchedLoader(URL[] jars) {
            super(jars, ServiceBusPropertyNameBrokerTest.class.getClassLoader());
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (PATCHED_PACKAGES.stream().noneMatch(name::startsWith)) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null) {
                    try {
                        loaded = findClass(name);
                    } catch (ClassNotFoundException notPatched) {
                        return super.loadClass(name, resolve);
                    }
                }
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
        }
    }
}
