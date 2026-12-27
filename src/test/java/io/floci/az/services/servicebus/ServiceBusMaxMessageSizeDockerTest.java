package io.floci.az.services.servicebus;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.apache.qpid.proton.Proton;
import org.apache.qpid.proton.amqp.Binary;
import org.apache.qpid.proton.amqp.UnsignedLong;
import org.apache.qpid.proton.amqp.messaging.Accepted;
import org.apache.qpid.proton.amqp.messaging.Data;
import org.apache.qpid.proton.amqp.messaging.Target;
import org.apache.qpid.proton.amqp.transport.DeliveryState;
import org.apache.qpid.proton.engine.BaseHandler;
import org.apache.qpid.proton.engine.Connection;
import org.apache.qpid.proton.engine.Delivery;
import org.apache.qpid.proton.engine.Event;
import org.apache.qpid.proton.engine.Sender;
import org.apache.qpid.proton.engine.Session;
import org.apache.qpid.proton.message.Message;
import org.apache.qpid.proton.reactor.Reactor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@QuarkusTest
@TestProfile(ServiceBusMaxMessageSizeDockerTest.WithLargeMessages.class)
@DisplayName("Service Bus broker with a raised message size limit (Docker required)")
class ServiceBusMaxMessageSizeDockerTest {

    private static final String NAMESPACE = "largemessages";
    private static final String QUEUE = "large";
    private static final long LIMIT = 4L * 1024 * 1024;
    private static final int BODY_BYTES = 2_202_009;
    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    public static class WithLargeMessages implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("%test.floci-az.services.service-bus.max-message-size-bytes", Long.toString(LIMIT));
        }
    }

    @Inject
    ServiceBusNamespaceManager namespaces;

    @Test
    void theBrokerAdvertisesTheLimitAndTakesAMessageOverOneMebibyte() throws Exception {
        boolean docker = Files.exists(Paths.get("/var/run/docker.sock")) || System.getenv("DOCKER_HOST") != null;
        assumeTrue(docker, "Docker is not available: skipping the broker start");
        try {
            ServiceBusNamespaceManager.NamespaceState broker = namespaces.startNamespace(NAMESPACE, 0, 0);
            namespaces.jolokiaCreateQueue(NAMESPACE, QUEUE, false, 60, 10,
                    new ServiceBusEntityXml.DuplicateDetectionSettings(false, 0),
                    ServiceBusEntityXml.messageLifetimeOf(null, false));

            LargeMessageSender sender = new LargeMessageSender(broker.jolokiaHost(), broker.amqpPort());
            sender.run();

            assertEquals(UnsignedLong.valueOf(LIMIT), sender.advertisedLimit);
            assertInstanceOf(Accepted.class, sender.outcome);
        } finally {
            namespaces.stopNamespace(NAMESPACE);
        }
    }

    /** Sends one message as soon as the broker gives credit, and keeps what the broker answered. */
    private static final class LargeMessageSender extends BaseHandler {

        private final String host;
        private final int port;
        private UnsignedLong advertisedLimit;
        private DeliveryState outcome;
        private boolean sent;

        LargeMessageSender(String host, int port) {
            this.host = host;
            this.port = port;
        }

        void run() throws Exception {
            Reactor reactor = Proton.reactor(this);
            reactor.setTimeout(100);
            reactor.start();
            long deadline = System.nanoTime() + TIMEOUT.toNanos();
            while (outcome == null && System.nanoTime() < deadline && reactor.process()) {
                Thread.onSpinWait();
            }
            reactor.stop();
            reactor.free();
        }

        @Override
        public void onReactorInit(Event event) {
            Connection connection = event.getReactor().connectionToHost(host, port, this);
            connection.setContainer("floci-az-large-message-test");
            connection.open();
            Session session = connection.session();
            session.open();
            Sender sender = session.sender("large-message-sender");
            Target target = new Target();
            target.setAddress(QUEUE);
            sender.setTarget(target);
            sender.open();
        }

        @Override
        public void onLinkRemoteOpen(Event event) {
            advertisedLimit = event.getLink().getRemoteMaxMessageSize();
        }

        @Override
        public void onLinkFlow(Event event) {
            if (sent || !(event.getLink() instanceof Sender sender) || sender.getCredit() == 0) {
                return;
            }
            sent = true;
            Message message = Message.Factory.create();
            message.setBody(new Data(new Binary(new byte[BODY_BYTES])));
            byte[] encoded = new byte[BODY_BYTES + 1024];
            int length = message.encode(encoded, 0, encoded.length);
            sender.delivery("large".getBytes(StandardCharsets.UTF_8));
            sender.send(encoded, 0, length);
            sender.advance();
        }

        @Override
        public void onDelivery(Event event) {
            Delivery delivery = event.getDelivery();
            if (delivery.getRemoteState() != null) {
                outcome = delivery.getRemoteState();
            }
        }
    }
}
