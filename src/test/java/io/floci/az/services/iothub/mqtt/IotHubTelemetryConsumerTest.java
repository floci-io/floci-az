package io.floci.az.services.iothub.mqtt;

import io.floci.az.services.iothub.IotHubRef;
import io.floci.az.services.iothub.IotHubTelemetry;

import org.apache.qpid.proton.amqp.Binary;
import org.apache.qpid.proton.amqp.messaging.ApplicationProperties;
import org.apache.qpid.proton.amqp.messaging.Data;
import org.apache.qpid.proton.amqp.messaging.MessageAnnotations;
import org.apache.qpid.proton.message.Message;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the consumer makes of a message on {@code iothub.telemetry}, as the broker's plugin stamped it. */
@DisplayName("IoT Hub: telemetry read from the broker")
class IotHubTelemetryConsumerTest {

    private static final IotHubRef HUB = new IotHubRef("AzureCloud", "hub1", 7);
    private static final Instant NOW = Instant.parse("2026-11-30T12:00:00Z");

    private static Message message(Map<String, Object> properties, byte[] body) {
        Message message = Message.Factory.create();
        message.setApplicationProperties(new ApplicationProperties(new HashMap<>(properties)));
        message.setBody(new Data(new Binary(body)));
        return message;
    }

    @Test
    void theStampsBecomeTheDeviceAndItsDecodedProperties() {
        byte[] payload = "{\"t\":21.5}".getBytes(StandardCharsets.UTF_8);
        IotHubTelemetry telemetry = IotHubTelemetryConsumer.telemetry(HUB, message(Map.of(
                IotHubTelemetryConsumer.DEVICE_ID_PROPERTY, "d1",
                IotHubTelemetryConsumer.MESSAGE_ID_PROPERTY, "m1",
                IotHubTelemetryConsumer.PROPERTIES_PROPERTY, "$.ct=application%2Fjson&$.ce=utf-8&room=lab",
                IotHubTelemetryConsumer.RETAIN_PROPERTY, false,
                IotHubTelemetryConsumer.GENERATION_ID_PROPERTY, "638700000000000001",
                "__AMQ_CID", "d1"), payload), NOW).orElseThrow();

        assertEquals(HUB, telemetry.hub());
        assertEquals("d1", telemetry.deviceId());
        assertEquals("638700000000000001", telemetry.generationId());
        assertArrayEquals(payload, telemetry.body());
        assertEquals("application/json", telemetry.contentType());
        assertEquals("utf-8", telemetry.contentEncoding());
        assertEquals(Map.of("room", "lab"), telemetry.applicationProperties());
        assertEquals(NOW, telemetry.enqueuedTime());
        assertEquals("m1", telemetry.id());
    }

    @Test
    void theEnqueuedTimeIsWhenTheBrokerTookTheMessage() {
        Message message = message(Map.of(IotHubTelemetryConsumer.DEVICE_ID_PROPERTY, "d1",
                IotHubTelemetryConsumer.MESSAGE_ID_PROPERTY, "m1",
                IotHubTelemetryConsumer.PROPERTIES_PROPERTY, ""), new byte[0]);
        Instant received = NOW.minusSeconds(90);
        message.setMessageAnnotations(new MessageAnnotations(new HashMap<>(Map.of(
                IotHubTelemetryConsumer.INGRESS_TIME, received.toEpochMilli()))));
        assertEquals(received, IotHubTelemetryConsumer.telemetry(HUB, message, NOW).orElseThrow().enqueuedTime(),
                "a backlog does not move it");
    }

    @Test
    void bytesThatAreNotAMessageAreReadAsNone() {
        Message message = message(Map.of(IotHubTelemetryConsumer.DEVICE_ID_PROPERTY, "d1",
                IotHubTelemetryConsumer.MESSAGE_ID_PROPERTY, "m1",
                IotHubTelemetryConsumer.PROPERTIES_PROPERTY, ""), new byte[]{1, 2});
        byte[] encoded = new byte[1024];
        int length = message.encode(encoded, 0, encoded.length);
        assertEquals("d1", IotHubTelemetryConsumer.read(HUB, encoded, length, NOW).orElseThrow().deviceId());

        assertTrue(IotHubTelemetryConsumer.read(HUB, encoded, 0, NOW).isEmpty(), "nothing read");
        assertTrue(IotHubTelemetryConsumer.read(HUB, encoded, -1, NOW).isEmpty(), "an error count");
        assertTrue(IotHubTelemetryConsumer.read(HUB, encoded, encoded.length + 1, NOW).isEmpty(), "past the end");
        assertTrue(IotHubTelemetryConsumer.read(HUB, new byte[]{0x00, 0x53, 0x75, (byte) 0xFF}, 4, NOW).isEmpty(),
                "not AMQP");
    }

    @Test
    void aRetainedPublishGetsTheMqttRetainProperty() {
        IotHubTelemetry telemetry = IotHubTelemetryConsumer.telemetry(HUB, message(Map.of(
                IotHubTelemetryConsumer.DEVICE_ID_PROPERTY, "d1",
                IotHubTelemetryConsumer.MESSAGE_ID_PROPERTY, "m1",
                IotHubTelemetryConsumer.PROPERTIES_PROPERTY, "",
                IotHubTelemetryConsumer.RETAIN_PROPERTY, true), new byte[0]), NOW).orElseThrow();
        assertEquals(Map.of("mqtt-retain", "true"), telemetry.applicationProperties());
    }

    @Test
    void aMessageWithoutTheBrokersIdIsNotTelemetry() {
        assertTrue(IotHubTelemetryConsumer.telemetry(HUB, message(Map.of(
                IotHubTelemetryConsumer.DEVICE_ID_PROPERTY, "d1",
                IotHubTelemetryConsumer.PROPERTIES_PROPERTY, ""), new byte[1]), NOW).isEmpty());
    }

    @Test
    void aMessageNamingNoDeviceIsNotTelemetry() {
        assertTrue(IotHubTelemetryConsumer.telemetry(HUB, message(Map.of("x", "y"), new byte[1]), NOW).isEmpty());
    }
}
