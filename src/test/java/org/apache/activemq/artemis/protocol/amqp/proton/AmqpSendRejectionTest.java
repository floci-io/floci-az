package org.apache.activemq.artemis.protocol.amqp.proton;

import org.apache.activemq.artemis.api.core.ActiveMQExceptionType;
import org.apache.activemq.artemis.protocol.amqp.broker.AMQPSessionCallback;
import org.apache.activemq.artemis.protocol.amqp.exceptions.ActiveMQAMQPException;
import org.apache.activemq.artemis.protocol.amqp.exceptions.ActiveMQAMQPNotFoundException;
import org.apache.qpid.proton.amqp.Symbol;
import org.apache.qpid.proton.amqp.messaging.Rejected;
import org.apache.qpid.proton.amqp.messaging.Source;
import org.apache.qpid.proton.amqp.transport.DeliveryState;
import org.apache.qpid.proton.engine.Delivery;
import org.apache.qpid.proton.engine.Receiver;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.net.URLClassLoader;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A broker plugin refuses a send with one of Azure's error conditions, such as
 * {@code com.microsoft:server-busy} when an Event Hubs partition does not take the event in time.
 * The client must get that condition, which the Azure SDKs retry, and not Artemis's own
 * {@code failed}, which they do not. Every other failed send keeps the broker's own outcome.
 *
 * <p>The tests run the patched receiver context, the class the hook goes into.
 */
class AmqpSendRejectionTest {

    private static final String RECEIVER_CONTEXT =
            "org.apache.activemq.artemis.protocol.amqp.proton.ProtonServerReceiverContext";

    private static PatchedReceiverLoader loader;
    private static Class<?> receiverContext;

    @BeforeAll
    static void loadFromPatchJar() throws Exception {
        loader = new PatchedReceiverLoader(PatchJarLoader.open());
        receiverContext = Class.forName(RECEIVER_CONTEXT, true, loader);
        assertSame(loader, receiverContext.getClassLoader(), "the patched class must be under test, not the stock one");
    }

    @AfterAll
    static void close() throws Exception {
        loader.close();
    }

    @Test
    @DisplayName("a send refused with an Azure condition is rejected with that condition and settled")
    void rejectsWithTheAzureCondition() throws Exception {
        Delivery delivery = mock(Delivery.class);

        Rejected rejected = failSend(delivery, new ActiveMQAMQPException(Symbol.valueOf("com.microsoft:server-busy"),
                "Partition 0 of eh1 is busy", ActiveMQExceptionType.GENERIC_EXCEPTION));

        assertEquals("com.microsoft:server-busy", rejected.getError().getCondition().toString());
        assertEquals("Partition 0 of eh1 is busy", rejected.getError().getDescription());
        verify(delivery).settle();
    }

    static Stream<Arguments> otherFailures() {
        return Stream.of(
                Arguments.of(new ActiveMQAMQPNotFoundException("Address eh9 does not exist")),
                Arguments.of(new IllegalStateException("Routing failed")));
    }

    @ParameterizedTest
    @MethodSource("otherFailures")
    @DisplayName("a send that fails otherwise keeps the broker's own rejection")
    void keepsTheBrokersOwnRejection(Exception failure) throws Exception {
        Delivery delivery = mock(Delivery.class);

        Rejected rejected = failSend(delivery, failure);

        assertEquals("failed", rejected.getError().getCondition().toString());
        assertEquals(failure.getMessage(), rejected.getError().getDescription());
        verify(delivery).settle();
    }

    /** Fails a send on a patched receiver context, as the broker does, and returns the outcome. */
    private static Rejected failSend(Delivery delivery, Exception failure) throws Exception {
        AMQPConnectionContext connection = mock(AMQPConnectionContext.class, RETURNS_DEEP_STUBS);
        doAnswer(call -> {
            call.<Runnable>getArgument(0).run();
            return null;
        }).when(connection).runNow(any(Runnable.class));
        Receiver link = mock(Receiver.class);
        when(link.getSource()).thenReturn(new Source());
        ProtonAbstractReceiver context = (ProtonAbstractReceiver) receiverContext
                .getConstructor(AMQPSessionCallback.class, AMQPConnectionContext.class, AMQPSessionContext.class,
                        Receiver.class)
                .newInstance(mock(AMQPSessionCallback.class), connection, mock(AMQPSessionContext.class), link);
        // The broker counts a delivery as pending when it starts the send.
        context.incrementSettle();

        context.deliveryFailed(delivery, link, failure);

        ArgumentCaptor<DeliveryState> outcome = ArgumentCaptor.forClass(DeliveryState.class);
        verify(delivery).disposition(outcome.capture());
        return assertInstanceOf(Rejected.class, outcome.getValue());
    }

    /**
     * Loads the receiver context from the patched jar ahead of the stock copy on the test classpath,
     * which {@link PatchJarLoader}'s parent-first loader would pick.
     */
    private static final class PatchedReceiverLoader extends URLClassLoader {

        private final URLClassLoader patchJar;

        PatchedReceiverLoader(URLClassLoader patchJar) {
            super(patchJar.getURLs(), patchJar.getParent());
            this.patchJar = patchJar;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.equals(RECEIVER_CONTEXT)) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null) {
                    loaded = findClass(name);
                }
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
        }

        @Override
        public void close() throws IOException {
            try {
                super.close();
            } finally {
                patchJar.close();
            }
        }
    }
}
