package io.floci.az.services.servicebus;

import io.floci.az.core.AmqpManagementReply;
import org.apache.qpid.proton.Proton;
import org.apache.qpid.proton.amqp.messaging.Accepted;
import org.apache.qpid.proton.amqp.messaging.Source;
import org.apache.qpid.proton.amqp.messaging.Target;
import org.apache.qpid.proton.engine.BaseHandler;
import org.apache.qpid.proton.engine.Connection;
import org.apache.qpid.proton.engine.Delivery;
import org.apache.qpid.proton.engine.Event;
import org.apache.qpid.proton.engine.Receiver;
import org.apache.qpid.proton.engine.Sender;
import org.apache.qpid.proton.engine.Session;
import org.apache.qpid.proton.message.Message;
import org.apache.qpid.proton.reactor.Reactor;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.function.UnaryOperator;

/**
 * Daemon thread that answers the rule requests of the subscriptions of one Service Bus namespace.
 *
 * <p>The broker's management plugin forwards each {@code add-rule}, {@code remove-rule} and
 * {@code enumerate-rules} request it receives on a {@code {topic}/Subscriptions/{sub}/$management}
 * node to the {@value #RULE_INTERCEPT_ADDRESS} queue, with the node's address in the
 * {@value #REPLY_ADDRESS_PROPERTY} application property. This reads that queue and sends each reply
 * to that address on an anonymous link. Like every management reply, it carries the stamp of the
 * requesting connection, so only that connection receives it.
 *
 * <p>Built the same way as {@link ServiceBusCbsResponder}; the rules live in floci-az, not in the
 * broker, which is why the broker cannot answer these requests itself.
 */
class ServiceBusRuleResponder {

    private static final Logger LOG = Logger.getLogger(ServiceBusRuleResponder.class);
    static final String RULE_INTERCEPT_ADDRESS = ServiceBusConfigGenerator.RULE_INTERCEPT_ADDRESS;
    /** Set by the management plugin, which duplicates the name. */
    static final String REPLY_ADDRESS_PROPERTY = "floci_reply_address";
    private static final long RECONNECT_BACKOFF_MS = 2_000;

    private final String host;
    private final int port;
    private final UnaryOperator<Message> replies;

    private volatile boolean running;
    private volatile Reactor currentReactor;
    private Thread thread;

    ServiceBusRuleResponder(String host, int port, UnaryOperator<Message> replies) {
        this.host = host;
        this.port = port;
        this.replies = replies;
    }

    void start() {
        running = true;
        thread = new Thread(this::run, "servicebus-rules-" + host + ":" + port);
        thread.setDaemon(true);
        thread.start();
        LOG.infov("Rule responder started for {0}:{1}", host, port);
    }

    void stop() {
        running = false;
        Reactor r = currentReactor;
        if (r != null) {
            r.stop();
        }
        if (thread != null) {
            thread.interrupt();
        }
    }

    private void run() {
        while (running) {
            Reactor reactor = null;
            try {
                reactor = Proton.reactor(new RuleHandler());
                currentReactor = reactor;
                reactor.run();
            } catch (Exception e) {
                if (running) {
                    LOG.debugv("Rule responder reconnecting ({0}:{1}): {2}", host, port, e.getMessage());
                }
            } finally {
                currentReactor = null;
                if (reactor != null) {
                    try {
                        reactor.free();
                    } catch (Exception e) {
                        LOG.debugv("Rule responder failed to free reactor ({0}:{1}): {2}",
                                host, port, e.getMessage());
                    }
                }
            }

            // Outside the catch, for the reason spelled out in ServiceBusCbsResponder: the reactor
            // also returns normally when the broker is unreachable.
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

    private class RuleHandler extends BaseHandler {

        private Sender responseSender;
        private int deliveryTag = 0;

        @Override
        public void onReactorInit(Event event) {
            Connection conn = event.getReactor().connectionToHost(host, port, this);
            conn.setContainer("floci-az-rule-responder");
            conn.open();
            Session session = conn.session();
            session.setProperties(new HashMap<>());
            session.open();

            Receiver receiver = session.receiver("rule-receiver");
            Source src = new Source();
            src.setAddress(RULE_INTERCEPT_ADDRESS);
            receiver.setSource(src);
            receiver.open();
            receiver.flow(100);

            // Anonymous: each reply names the management node it goes to.
            responseSender = session.sender("rule-reply-sender");
            responseSender.setTarget(new Target());
            responseSender.open();
        }

        @Override
        public void onDelivery(Event event) {
            Delivery delivery = event.getDelivery();
            if (!(delivery.getLink() instanceof Receiver receiver)) {
                return;
            }
            if (!delivery.isReadable() || delivery.isPartial()) {
                return;
            }

            byte[] buf = new byte[delivery.pending()];
            int n = receiver.recv(buf, 0, buf.length);
            receiver.advance();

            Message request = Message.Factory.create();
            request.decode(buf, 0, n);
            Object replyAddress = request.getApplicationProperties() == null
                    ? null : request.getApplicationProperties().getValue().get(REPLY_ADDRESS_PROPERTY);
            if (replyAddress != null) {
                Message reply = replies.apply(request);
                reply.setAddress(replyAddress.toString());
                byte[] encoded = AmqpManagementReply.encode(reply);
                byte[] tag = Integer.toString(deliveryTag++).getBytes(StandardCharsets.UTF_8);
                Delivery resp = responseSender.delivery(tag);
                responseSender.send(encoded, 0, encoded.length);
                responseSender.advance();
                resp.settle();
            } else {
                LOG.warnv("Dropping a rule request without {0}", REPLY_ADDRESS_PROPERTY);
            }

            delivery.disposition(Accepted.getInstance());
            delivery.settle();
            receiver.flow(1);
        }

        @Override
        public void onTransportError(Event event) {
            LOG.debugv("Rule responder transport error for {0}:{1}", host, port);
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
