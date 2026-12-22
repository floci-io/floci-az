package org.apache.activemq.artemis.protocol.amqp.proton;

import org.apache.activemq.artemis.api.core.Message;
import org.apache.activemq.artemis.api.core.SimpleString;
import org.apache.activemq.artemis.core.paging.PagingStore;
import org.apache.activemq.artemis.protocol.amqp.broker.AMQPStandardMessage;
import org.apache.qpid.proton.Proton;
import org.apache.qpid.proton.amqp.Symbol;
import org.apache.qpid.proton.amqp.messaging.AmqpValue;
import org.apache.qpid.proton.amqp.messaging.ApplicationProperties;
import org.apache.qpid.proton.amqp.messaging.Modified;
import org.apache.qpid.proton.amqp.messaging.Rejected;
import org.apache.qpid.proton.amqp.transport.ErrorCondition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URLClassLoader;
import java.time.Instant;
import java.util.Arrays;
import java.util.Date;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ServiceBusDeadLetterSupportTest {

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void rejectionBalancesTheRoutedSourceCharge(boolean properties, boolean metadata) throws Exception {
        // Qualify Proton Message to distinguish it from the Artemis Message under test.
        org.apache.qpid.proton.message.Message encoded = Proton.message();
        encoded.setBody(new AmqpValue("payload"));
        if (properties) {
            encoded.setApplicationProperties(new ApplicationProperties(Map.of("custom", "preserved")));
        }
        byte[] bytes = new byte[4096];
        int length = encoded.encode(bytes, 0, bytes.length);
        Message message = new AMQPStandardMessage(0, Arrays.copyOf(bytes, length), null);
        PagingStore source = mock(PagingStore.class);
        AtomicLong addressSize = new AtomicLong();
        doAnswer(call -> {
            addressSize.addAndGet(call.getArgument(0, Integer.class));
            return null;
        })
                .when(source).addSize(anyInt(), eq(false));
        message.setOwner(source);
        message.refUp();
        source.addSize(message.getMemoryEstimate(), false);
        message.routed();
        Rejected rejected = new Rejected();
        ErrorCondition error = new ErrorCondition();
        error.setInfo(metadata ? Map.of(Symbol.valueOf("DeadLetterReason"), "poison") : Map.of());
        rejected.setError(error);
        try (URLClassLoader loader = PatchJarLoader.open()) {
            Class<?> support = Class.forName(
                    "org.apache.activemq.artemis.protocol.amqp.proton.ServiceBusDeadLetterSupport", true, loader);
            support.getMethod("apply", Message.class, Rejected.class).invoke(null, message, rejected);
        }
        // Native QueueImpl.move copies to the DLQ before refDown removes the source charge.
        Message copy = message.copy(2, true);
        if (properties) {
            assertEquals("preserved", copy.getObjectProperty("custom"));
        }
        if (metadata) {
            assertEquals("poison", copy.getObjectProperty("DeadLetterReason"));
        }
        assertEquals(0, message.refDown());
        source.addSize(-message.getMemoryEstimate(), false);
        assertEquals(0, addressSize.get(), "The last source reference must release exactly its charge");
    }

    @Test
    void convertsUnsupportedDeadLetterProperties() throws Exception {
        Message message = mock(Message.class);
        Rejected rejected = new Rejected();
        ErrorCondition error = new ErrorCondition();
        Instant modifiedAt = Instant.parse("2026-08-28T00:00:00Z");
        error.setInfo(Map.of(
                Symbol.valueOf("modified-at"), Date.from(modifiedAt),
                Symbol.valueOf("attempt"), 3));
        rejected.setError(error);

        try (URLClassLoader loader = PatchJarLoader.open()) {
            Class<?> support = Class.forName(
                    "org.apache.activemq.artemis.protocol.amqp.proton.ServiceBusDeadLetterSupport",
                    true,
                    loader);
            support.getMethod("apply", Message.class, Rejected.class)
                    .invoke(null, message, rejected);
        }

        verify(message).putObjectProperty("modified-at", modifiedAt.toString());
        verify(message).putObjectProperty("attempt", 3);
        verify(message).reencode();
    }

    @Test
    void abandonAppliesPropertiesToModifyBeforeRedelivery() throws Exception {
        org.apache.qpid.proton.message.Message encoded = Proton.message();
        encoded.setBody(new AmqpValue("payload"));
        encoded.setApplicationProperties(new ApplicationProperties(Map.of("custom", "preserved")));
        byte[] bytes = new byte[4096];
        int length = encoded.encode(bytes, 0, bytes.length);
        Message message = new AMQPStandardMessage(0, Arrays.copyOf(bytes, length), null);
        // The Service Bus SDKs send abandon's properties to modify as the modified outcome's annotations.
        Modified modified = new Modified();
        modified.setDeliveryFailed(true);
        modified.setUndeliverableHere(false);
        modified.setMessageAnnotations(Map.of(Symbol.valueOf("attempt-note"), "retry-1"));

        try (URLClassLoader loader = PatchJarLoader.open()) {
            Class<?> support = Class.forName(
                    "org.apache.activemq.artemis.protocol.amqp.proton.ServiceBusDeadLetterSupport", true, loader);
            support.getMethod("apply", Message.class, Modified.class).invoke(null, message, modified);
        }

        Message redelivered = message.copy(2, true);
        assertEquals("retry-1", redelivered.getObjectProperty("attempt-note"));
        assertEquals("preserved", redelivered.getObjectProperty("custom"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"DeadLetterReason", "deadLetterReason", "deadletterreason"})
    void deadLetterDeliversItsReasonUnderTheSystemName(String suppliedName) throws Exception {
        org.apache.qpid.proton.message.Message encoded = Proton.message();
        encoded.setBody(new AmqpValue("payload"));
        encoded.setApplicationProperties(new ApplicationProperties(Map.of("deadletterreason", "sent")));
        byte[] bytes = new byte[4096];
        int length = encoded.encode(bytes, 0, bytes.length);
        Message message = new AMQPStandardMessage(0, Arrays.copyOf(bytes, length), null);
        ErrorCondition error = new ErrorCondition(Symbol.valueOf("com.microsoft:dead-letter"), null);
        error.setInfo(Map.of(Symbol.valueOf(suppliedName), "poison"));
        Rejected rejected = new Rejected();
        rejected.setError(error);

        try (URLClassLoader loader = PatchJarLoader.open()) {
            Class<?> support = Class.forName(
                    "org.apache.activemq.artemis.protocol.amqp.proton.ServiceBusDeadLetterSupport", true, loader);
            support.getMethod("apply", Message.class, Rejected.class).invoke(null, message, rejected);
        }

        Message deadLetter = message.copy(2, true);
        assertEquals(Set.of(SimpleString.of("DeadLetterReason")), deadLetter.getPropertyNames());
        assertEquals("poison", deadLetter.getObjectProperty("DeadLetterReason"));
    }

    @Test
    void abandonUpdatesAPropertyNamedInAnotherCase() throws Exception {
        org.apache.qpid.proton.message.Message encoded = Proton.message();
        encoded.setBody(new AmqpValue("payload"));
        encoded.setApplicationProperties(new ApplicationProperties(Map.of("Attempt-Note", "first")));
        byte[] bytes = new byte[4096];
        int length = encoded.encode(bytes, 0, bytes.length);
        Message message = new AMQPStandardMessage(0, Arrays.copyOf(bytes, length), null);
        Modified modified = new Modified();
        modified.setDeliveryFailed(true);
        modified.setMessageAnnotations(Map.of(Symbol.valueOf("attempt-note"), "retry-1"));

        try (URLClassLoader loader = PatchJarLoader.open()) {
            Class<?> support = Class.forName(
                    "org.apache.activemq.artemis.protocol.amqp.proton.ServiceBusDeadLetterSupport", true, loader);
            support.getMethod("apply", Message.class, Modified.class).invoke(null, message, modified);
        }

        Message redelivered = message.copy(2, true);
        assertEquals(Set.of(SimpleString.of("Attempt-Note")), redelivered.getPropertyNames());
        assertEquals("retry-1", redelivered.getObjectProperty("Attempt-Note"));
    }

    @Test
    void abandonKeepsTimestampAndUuidPropertyTypes() throws Exception {
        org.apache.qpid.proton.message.Message encoded = Proton.message();
        encoded.setBody(new AmqpValue("payload"));
        byte[] bytes = new byte[4096];
        int length = encoded.encode(bytes, 0, bytes.length);
        Message message = new AMQPStandardMessage(0, Arrays.copyOf(bytes, length), null);
        Date retriedAt = Date.from(Instant.parse("2026-11-15T00:00:00Z"));
        UUID attemptId = UUID.fromString("6f9619ff-8b86-d011-b42d-00c04fc964ff");
        Modified modified = new Modified();
        modified.setDeliveryFailed(true);
        modified.setMessageAnnotations(Map.of(
                Symbol.valueOf("retried-at"), retriedAt, Symbol.valueOf("attempt-id"), attemptId));

        try (URLClassLoader loader = PatchJarLoader.open()) {
            Class<?> support = Class.forName(
                    "org.apache.activemq.artemis.protocol.amqp.proton.ServiceBusDeadLetterSupport", true, loader);
            support.getMethod("apply", Message.class, Modified.class).invoke(null, message, modified);
        }

        Message redelivered = message.copy(2, true);
        assertEquals(retriedAt, redelivered.getObjectProperty("retried-at"));
        assertEquals(attemptId, redelivered.getObjectProperty("attempt-id"));
    }

    @Test
    void abandonWithoutPropertiesLeavesTheMessageUnchanged() throws Exception {
        Message message = mock(Message.class);

        try (URLClassLoader loader = PatchJarLoader.open()) {
            Class<?> support = Class.forName(
                    "org.apache.activemq.artemis.protocol.amqp.proton.ServiceBusDeadLetterSupport", true, loader);
            support.getMethod("apply", Message.class, Modified.class).invoke(null, message, new Modified());
        }

        verifyNoInteractions(message);
    }
}
