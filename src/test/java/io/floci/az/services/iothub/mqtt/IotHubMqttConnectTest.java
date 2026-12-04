package io.floci.az.services.iothub.mqtt;

import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The front door reads only the CONNECT packet, and forwards it to the broker without the password. */
@DisplayName("IoT Hub MQTT: the CONNECT packet")
class IotHubMqttConnectTest {

    private static final String USER = "hub1.azure-devices.net/d1/?api-version=2021-04-12";
    private static final String TOKEN = "SharedAccessSignature sr=hub1.azure-devices.net%2Fdevices%2Fd1&sig=x&se=1";

    private static byte[] connect(int level, int flags, String clientId, String willTopic, String user,
                                  String password) {
        return MqttTestPackets.connect(level, flags, clientId, willTopic, user, password);
    }

    @Test
    void theFieldsADeviceSendsAreRead() throws Exception {
        IotHubMqttConnect connect = IotHubMqttConnect.parse(connect(4, 0xC0 | 0x02, "d1", null, USER, TOKEN));
        assertEquals(4, connect.protocolLevel());
        assertEquals(60, connect.keepAlive());
        assertEquals("d1", connect.clientId());
        assertEquals(USER, connect.username());
        assertEquals(TOKEN, connect.passwordText());
        assertNull(connect.willTopic());
    }

    @Test
    void theBrokerGetsTheConnectWithTheSecretInsteadOfThePassword() throws Exception {
        byte[] withWill = connect(4, 0xC0 | 0x04 | 0x08 | 0x02, "d1", "devices/d1/messages/events/", USER, TOKEN);
        IotHubMqttConnect connect = IotHubMqttConnect.parse(withWill);
        assertArrayEquals(connect(4, 0x80 | 0x04 | 0x08 | 0x02, "d1", "devices/d1/messages/events/",
                "s3cret:638700000000000001:" + USER, null), connect.forBroker("s3cret", "638700000000000001"));
        assertNull(IotHubMqttConnect.parse(connect.forBroker("s3cret", "638700000000000001")).password());
    }

    @Test
    void aLongTokenNeedsATwoByteRemainingLength() throws Exception {
        String token = TOKEN + "x".repeat(300);
        byte[] packet = connect(4, 0xC0, "d1", null, USER, token);
        assertEquals(packet.length, IotHubMqttConnect.packetLength(packet, packet.length));
        assertEquals(-1, IotHubMqttConnect.packetLength(packet, 2), "the length's second byte has not arrived");
        IotHubMqttConnect connect = IotHubMqttConnect.parse(packet);
        assertEquals(token, connect.passwordText());
        byte[] forwarded = connect.forBroker("s3cret", "638700000000000001");
        assertEquals(forwarded.length, IotHubMqttConnect.packetLength(forwarded, forwarded.length));
    }

    @Test
    void anotherProtocolLevelIsReadAsFarAsItsLevel() throws Exception {
        assertEquals(5, IotHubMqttConnect.parse(connect(5, 0xC0, "d1", null, USER, TOKEN)).protocolLevel());
        assertEquals(MqttConnectOptions.MQTT_VERSION_3_1_1, IotHubMqttConnect.MQTT_3_1_1);
    }

    @Test
    void anythingButAWellFormedConnectIsMalformed() {
        assertThrows(IotHubMqttConnect.MalformedException.class,
                () -> IotHubMqttConnect.packetLength(new byte[]{0x30, 0x00}, 2), "a PUBLISH first");
        assertThrows(IotHubMqttConnect.MalformedException.class,
                () -> IotHubMqttConnect.parse(connect(4, 0x01, "d1", null, null, null)), "the reserved flag");
        byte[] truncated = connect(4, 0xC0, "d1", null, USER, TOKEN);
        truncated[1] = (byte) (truncated[1] - 5);
        assertThrows(IotHubMqttConnect.MalformedException.class,
                () -> IotHubMqttConnect.parse(Arrays.copyOf(truncated, truncated.length - 5)));
        assertThrows(IotHubMqttConnect.MalformedException.class,
                () -> IotHubMqttConnect.packetLength(new byte[]{0x10, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF,
                        (byte) 0xFF}, 5), "a five-byte remaining length");
    }

    @Test
    void aStringThatIsNotWellFormedUtf8OrHoldsNulIsMalformed() {
        byte[] badUtf8 = connect(4, 0xC0, "d1", null, USER, TOKEN);
        int at = indexOf(badUtf8, "d1".getBytes(StandardCharsets.UTF_8));
        badUtf8[at] = (byte) 0xC3;
        badUtf8[at + 1] = (byte) 0x28;
        assertThrows(IotHubMqttConnect.MalformedException.class, () -> IotHubMqttConnect.parse(badUtf8));
        assertThrows(IotHubMqttConnect.MalformedException.class,
                () -> IotHubMqttConnect.parse(connect(4, 0xC0, "d\u00001", null, USER, TOKEN)));
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            if (Arrays.equals(haystack, i, i + needle.length, needle, 0, needle.length)) {
                return i;
            }
        }
        throw new AssertionError("not found");
    }

    @Test
    void aRefusalIsAConnackWithItsReturnCode() {
        assertArrayEquals(new byte[]{0x20, 0x02, 0x00, 0x05},
                IotHubMqttConnect.connack(IotHubMqttConnect.NOT_AUTHORIZED));
    }
}
