package io.floci.az.services.iothub.mqtt;

import io.floci.az.services.iothub.IotHubDeviceMessages;
import io.floci.az.services.servicebus.ServiceBusNamespaceManager;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.mqtt.MqttMessageBuilders;
import io.netty.handler.codec.mqtt.MqttPublishMessage;
import io.netty.handler.codec.mqtt.MqttQoS;
import io.netty.handler.codec.mqtt.MqttSubscribeMessage;
import io.netty.handler.codec.mqtt.MqttVersion;
import org.apache.activemq.artemis.api.core.ActiveMQSecurityException;
import org.apache.activemq.artemis.api.core.Message;
import org.apache.activemq.artemis.api.core.QueueConfiguration;
import org.apache.activemq.artemis.api.core.RoutingType;
import org.apache.activemq.artemis.api.core.SimpleString;
import org.apache.activemq.artemis.core.config.WildcardConfiguration;
import org.apache.activemq.artemis.core.message.impl.CoreMessage;
import org.apache.activemq.artemis.core.protocol.mqtt.MQTTInterceptor;
import org.apache.activemq.artemis.core.server.ActiveMQServer;
import org.apache.activemq.artemis.core.server.Queue;
import org.apache.activemq.artemis.core.server.ServerSession;
import org.apache.activemq.artemis.core.server.impl.AddressInfo;
import org.apache.activemq.artemis.core.server.plugin.ActiveMQServerPlugin;
import org.apache.activemq.artemis.spi.core.protocol.RemotingConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The plugin that keeps a hub's devices on their own topics. The addresses are the ones Artemis makes of the MQTT
 * topics: {@code /} becomes {@code .}, and a {@code .} of the topic becomes {@code \.}.
 */
@DisplayName("IoT Hub: the broker plugin that binds devices to their topics")
class IotHubTelemetryPluginTest {

    private static final String SECRET = "s3cret";
    /** The user name floci-az forwards: the broker's secret, then the device's user name. */
    private static final String USER = SECRET + ":638700000000000001:hub1.azure-devices.net/d1/?api-version=2021-04-12";

    private static URLClassLoader loader;
    private static ActiveMQServerPlugin plugin;
    private static MQTTInterceptor interceptor;
    /** The broker's queues by name, and their addresses' routing; the interceptor looks subscriptions up here. */
    private static final Map<String, String> QUEUES = new HashMap<>();
    private static final Map<String, RoutingType> ADDRESSES = new HashMap<>();

    @BeforeAll
    static void loadPlugin() throws Exception {
        URL jar = IotHubTelemetryPluginTest.class.getResource(ServiceBusNamespaceManager.ARTEMIS_EXTENSION_RESOURCE);
        assertNotNull(jar, "the build writes " + ServiceBusNamespaceManager.ARTEMIS_EXTENSION_RESOURCE);
        loader = new URLClassLoader(new URL[]{jar}, IotHubTelemetryPluginTest.class.getClassLoader());
        plugin = (ActiveMQServerPlugin) Class.forName(IotHubBrokerConfigGenerator.PLUGIN_CLASS, true, loader)
                .getDeclaredConstructor().newInstance();
        plugin.init(Map.of("secret", SECRET));
        interceptor = (MQTTInterceptor) Class.forName(IotHubBrokerConfigGenerator.PACKET_INTERCEPTOR_CLASS, true,
                loader).getDeclaredConstructor().newInstance();
        ActiveMQServer server = mock(ActiveMQServer.class, RETURNS_DEEP_STUBS);
        when(server.getConfiguration().getWildcardConfiguration()).thenReturn(new WildcardConfiguration());
        when(server.locateQueue(any(SimpleString.class))).thenAnswer(call -> {
            String address = QUEUES.get(call.getArgument(0).toString());
            if (address == null) {
                return null;
            }
            Queue queue = mock(Queue.class);
            when(queue.getAddress()).thenReturn(SimpleString.of(address));
            return queue;
        });
        when(server.getAddressInfo(any(SimpleString.class))).thenAnswer(call -> {
            RoutingType routing = ADDRESSES.get(call.getArgument(0).toString());
            return routing == null ? null : new AddressInfo(call.getArgument(0), routing);
        });
        plugin.registered(server);
        // As a hub's broker has them: floci-az's telemetry queue, and the MQTT session store.
        QUEUES.put("iothub.telemetry", "iothub.telemetry");
        ADDRESSES.put("iothub.telemetry", RoutingType.ANYCAST);
        QUEUES.put("$sys.mqtt.sessions", "$sys.mqtt.sessions");
        ADDRESSES.put("$sys.mqtt.sessions", RoutingType.ANYCAST);
        // A device's durable cloud-to-device subscription, kept for its next connection.
        QUEUES.put("d1.devices.d1.messages.devicebound.#", "devices.d1.messages.devicebound.#");
        ADDRESSES.put("devices.d1.messages.devicebound.#", RoutingType.MULTICAST);
    }

    private static boolean subscribe(String clientId, String topicFilter) throws Exception {
        MqttSubscribeMessage subscribe = MqttMessageBuilders.subscribe().messageId(1)
                .addSubscription(MqttQoS.AT_LEAST_ONCE, topicFilter).build();
        RemotingConnection connection = mock(RemotingConnection.class);
        when(connection.getClientID()).thenReturn(clientId);
        return interceptor.intercept(subscribe, connection);
    }

    /** Whether a publish by {@code d1} to its telemetry topic at {@code qos} gets past the interceptor. */
    private static boolean publish(MqttQoS qos) throws Exception {
        MqttPublishMessage publish = MqttMessageBuilders.publish().messageId(1).qos(qos)
                .topicName("devices/d1/messages/events/").payload(Unpooled.EMPTY_BUFFER).build();
        RemotingConnection connection = mock(RemotingConnection.class);
        when(connection.getClientID()).thenReturn("d1");
        return interceptor.intercept(publish, connection);
    }

    /** Whether a CONNECT with a will message at {@code willQos}, or none when null, gets past the interceptor. */
    private static boolean connectWithWill(MqttQoS willQos) throws Exception {
        MqttMessageBuilders.ConnectBuilder connect = MqttMessageBuilders.connect().clientId("d1")
                .protocolVersion(MqttVersion.MQTT_3_1_1);
        if (willQos != null) {
            connect.willFlag(true).willQoS(willQos).willTopic("devices/d1/messages/events/")
                    .willMessage(new byte[]{1});
        }
        return interceptor.intercept(connect.build(), mock(RemotingConnection.class));
    }

    @AfterAll
    static void close() throws Exception {
        loader.close();
    }

    private static ServerSession session(String protocol, String user) {
        ServerSession session = mock(ServerSession.class);
        RemotingConnection connection = mock(RemotingConnection.class);
        when(connection.getProtocolName()).thenReturn(protocol);
        when(session.getRemotingConnection()).thenReturn(connection);
        when(session.getUsername()).thenReturn(user);
        return session;
    }

    private static Message send(String address) throws Exception {
        return send(USER, address);
    }

    /** A publish to {@code address} by an MQTT session with the user name {@code user}. */
    private static Message send(String user, String address) throws Exception {
        Message message = new CoreMessage(1, 64);
        message.setAddress(address);
        plugin.beforeSend(session("MQTT", user), null, message, false, false);
        return message;
    }

    @Test
    void theEmulatorReadsTheNamesAndLimitThePluginUses() throws Exception {
        Class<?> type = plugin.getClass();
        assertEquals(constant(type, "DEVICE_ID_PROPERTY"), IotHubTelemetryConsumer.DEVICE_ID_PROPERTY);
        assertEquals(constant(type, "PROPERTIES_PROPERTY"), IotHubTelemetryConsumer.PROPERTIES_PROPERTY);
        assertEquals(constant(type, "GENERATION_ID_PROPERTY"), IotHubTelemetryConsumer.GENERATION_ID_PROPERTY);
        assertEquals(constant(type, "MESSAGE_ID_PROPERTY"), IotHubTelemetryConsumer.MESSAGE_ID_PROPERTY);
        assertEquals(constant(type, "TELEMETRY_QUEUE"), IotHubBrokerConfigGenerator.TELEMETRY_QUEUE);
        assertEquals(constant(type, "MAX_MESSAGE_BYTES"), IotHubDeviceMessages.MAX_MESSAGE_BYTES,
                "a message is limited alike over MQTT and HTTPS");
    }

    /** A static field of the plugin, which is built apart from floci-az and so cannot share its constants. */
    private static Object constant(Class<?> type, String name) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }

    @Test
    void aPublishToTheDevicesOwnTopicIsStampedWithTheDeviceAndItsBag() throws Exception {
        Message message = send("devices.d1.messages.events.$\\.ct=application%2Fjson&$\\.ce=utf-8");
        assertEquals("d1", message.getStringProperty("floci_iothub_device_id"));
        assertEquals("638700000000000001", message.getStringProperty("floci_iothub_generation_id"),
                "the generation of the device floci-az authenticated goes with the message");
        assertEquals("$.ct=application%2Fjson&$.ce=utf-8", message.getStringProperty("floci_iothub_properties"));
    }

    @Test
    void eachPublishIsStampedWithAnIdOfItsOwn() throws Exception {
        String first = send("devices.d1.messages.events.").getStringProperty("floci_iothub_message_id");
        String second = send("devices.d1.messages.events.").getStringProperty("floci_iothub_message_id");
        assertNotNull(first);
        assertNotEquals(first, second);
    }

    @ParameterizedTest
    @ValueSource(strings = {"devices.d1.messages.events.", "devices.d1.messages.events"})
    void aPublishWithoutABagHasAnEmptyOne(String address) throws Exception {
        assertEquals("", send(address).getStringProperty("floci_iothub_properties"));
    }

    @Test
    void aDeviceIdWithADotIsOneWord() throws Exception {
        Message message = send(SECRET + ":638700000000000001:hub1.azure-devices.net/a.b/?api-version=2021-04-12",
                "devices.a\\.b.messages.events.k=v");
        assertEquals("a.b", message.getStringProperty("floci_iothub_device_id"));
        assertEquals("k=v", message.getStringProperty("floci_iothub_properties"));
    }

    /** A publish of a {@code bodyBytes}-byte body to the device's topic with the property bag {@code bag}. */
    private static Message sendSized(int bodyBytes, String bag) throws Exception {
        Message message = new CoreMessage(1, bodyBytes + 64);
        message.toCore().getBodyBuffer().writeBytes(new byte[bodyBytes]);
        message.setAddress("devices.d1.messages.events." + bag);
        plugin.beforeSend(session("MQTT", USER), null, message, false, false);
        return message;
    }

    @Test
    void aMessageOverIotHubs256KbIsRefusedCountingItsProperties() throws Exception {
        int limit = 256 * 1024;
        assertEquals("d1", sendSized(limit, "").getStringProperty("floci_iothub_device_id"));
        assertThrows(ActiveMQSecurityException.class, () -> sendSized(limit + 1, ""));
        assertThrows(ActiveMQSecurityException.class, () -> sendSized(limit - 2, "k=v"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"devices.d2.messages.events.", "devices.d1.messages.devicebound.", "devices.d1",
            "twin.res", "iothub.telemetry", "devices.d1.messages.eventsx."})
    void aPublishAnywhereElseIsUnauthorized(String address) {
        assertThrows(ActiveMQSecurityException.class, () -> send(address));
    }

    @ParameterizedTest
    @ValueSource(strings = {"s3cret:nobody", "s3cret:1:nobody", "hub1.azure-devices.net/d1/?api-version=2021-04-12",
            "s3cret:hub1.azure-devices.net/d1/?api-version=2021-04-12", "s3cret::hub1.azure-devices.net/d1/",
            "guess:hub1.azure-devices.net/d1/?api-version=2021-04-12"})
    void aSessionWithoutTheSecretAndADeviceInItsUserNameCannotPublish(String user) {
        assertThrows(ActiveMQSecurityException.class, () -> send(user, "devices.d1.messages.events."));
    }

    private static void createSession(String protocol, String user) throws Exception {
        RemotingConnection connection = mock(RemotingConnection.class);
        when(connection.getProtocolName()).thenReturn(protocol);
        plugin.beforeCreateSession("s", user, 0, connection, true, true, false, false, null, null, false, null,
                null);
    }

    @Test
    void onlyFlociAzsSessionsAreCreated() {
        assertDoesNotThrow(() -> createSession("MQTT", USER));
        assertDoesNotThrow(() -> createSession("AMQP", SECRET));
        assertThrows(ActiveMQSecurityException.class,
                () -> createSession("MQTT", "hub1.azure-devices.net/d1/?api-version=2021-04-12"), "no secret");
        assertThrows(ActiveMQSecurityException.class,
                () -> createSession("MQTT", "guess:hub1.azure-devices.net/d1/"), "a wrong secret");
        assertThrows(ActiveMQSecurityException.class, () -> createSession("MQTT", null));
        assertThrows(ActiveMQSecurityException.class, () -> createSession("AMQP", null), "an anonymous login");
        assertThrows(ActiveMQSecurityException.class, () -> createSession("AMQP", "guess"));
        assertThrows(ActiveMQSecurityException.class, () -> createSession("CORE", SECRET));
    }

    @Test
    void amqpSessionsAreLeftAlone() throws Exception {
        Message message = new CoreMessage(1, 64);
        message.setAddress("iothub.telemetry");
        plugin.beforeSend(session("AMQP", null), null, message, false, false);
        assertNull(message.getStringProperty("floci_iothub_device_id"));
    }

    /** The core address Artemis makes of an MQTT topic, as its MQTT protocol does. */
    private static String coreAddress(String topic) {
        WildcardConfiguration mqtt = new WildcardConfiguration().setDelimiter('/').setAnyWords('#')
                .setSingleWord('+');
        return mqtt.convert(topic, new WildcardConfiguration());
    }

    @Test
    void charactersArtemisEscapesComeBackAsTheDeviceSentThem() throws Exception {
        Message message = send(SECRET + ":638700000000000001:hub1.azure-devices.net/d*.1/?api-version=2021-04-12",
                coreAddress("devices/d*.1/messages/events/k=a*b&p=c%5Cd\\e"));
        assertEquals("d*.1", message.getStringProperty("floci_iothub_device_id"));
        assertEquals("k=a*b&p=c%5Cd\\e", message.getStringProperty("floci_iothub_properties"));

        String address = coreAddress("devices/d*.1/messages/devicebound/#");
        assertDoesNotThrow(() -> plugin.beforeCreateQueue(QueueConfiguration.of("d*.1." + address)
                .setAddress(address)));
    }

    @Test
    void aDeviceMaySubscribeOnlyToItsOwnCloudToDeviceTopic() {
        assertDoesNotThrow(() -> plugin.beforeCreateQueue(QueueConfiguration
                .of("d1.devices.d1.messages.devicebound.#").setAddress("devices.d1.messages.devicebound.#")));
        assertThrows(ActiveMQSecurityException.class, () -> plugin.beforeCreateQueue(QueueConfiguration
                .of("d1.devices.d2.messages.devicebound.#").setAddress("devices.d2.messages.devicebound.#")));
        assertThrows(ActiveMQSecurityException.class, () -> plugin.beforeCreateQueue(QueueConfiguration
                .of("d1.devices.d1.messages.events.#").setAddress("devices.d1.messages.events.#")));
        assertThrows(ActiveMQSecurityException.class,
                () -> plugin.beforeCreateQueue(QueueConfiguration.of("d1.#").setAddress("#")));
    }

    @Test
    void aDeviceIdShapedLikeABrokerQueueGetsNoExemption() {
        assertThrows(ActiveMQSecurityException.class, () -> plugin.beforeCreateQueue(QueueConfiguration
                .of("activemq.attacker.devices.victim.messages.devicebound.#")
                .setAddress("devices.victim.messages.devicebound.#")));
        assertThrows(ActiveMQSecurityException.class, () -> plugin.beforeCreateQueue(QueueConfiguration
                .of("$sys.devices.victim.messages.devicebound.#").setAddress("devices.victim.messages.devicebound.#")));
    }

    @Test
    void aSubscriptionThatWouldReadAQueueTheDeviceDidNotMakeIsStoppedBeforeArtemisFindsIt() throws Exception {
        assertFalse(subscribe("iothub", "telemetry"), "names the telemetry queue as {clientId}.{topic}");
        assertFalse(subscribe("d1", "iothub/telemetry"), "binds the telemetry address's own queue");
        assertFalse(subscribe("d1", "$sys/mqtt/sessions"), "binds the MQTT session store");
        assertFalse(subscribe("d2", "$share/d1/devices/d1/messages/devicebound/#"), "its group names the queue");
        assertFalse(subscribe("d1.devices.d1.messages", "devicebound/#"), "names another device's queue");
    }

    @Test
    void aSubscriptionArtemisMakesAQueueForIsLeftToThePlugin() throws Exception {
        assertTrue(subscribe("d1", "devices/d1/messages/devicebound/#"), "its own durable subscription again");
        assertTrue(subscribe("d2", "devices/d2/messages/devicebound/#"));
        // The plugin refuses this one with SUBACK 0x80 when Artemis creates its queue.
        assertTrue(subscribe("d2", "devices/d1/messages/devicebound/#"));
        assertTrue(subscribe("d1", "$iothub/twin/res/#"));
    }

    @Test
    void theBrokersOwnQueuesAreCreated() {
        assertDoesNotThrow(() -> plugin.beforeCreateQueue(
                QueueConfiguration.of("iothub.telemetry").setAddress("iothub.telemetry")));
        assertDoesNotThrow(() -> plugin.beforeCreateQueue(
                QueueConfiguration.of("$sys.mqtt.sessions").setAddress("$sys.mqtt.sessions")));
    }

    @Test
    void aQos2PublishClosesTheConnectionAsIotHubDoes() throws Exception {
        assertTrue(publish(MqttQoS.AT_MOST_ONCE));
        assertTrue(publish(MqttQoS.AT_LEAST_ONCE));
        assertFalse(publish(MqttQoS.EXACTLY_ONCE));
    }

    @Test
    void aQos2WillClosesTheConnectionAsTheBrokerWouldPublishItUnchecked() throws Exception {
        assertTrue(connectWithWill(null));
        assertTrue(connectWithWill(MqttQoS.AT_LEAST_ONCE));
        assertFalse(connectWithWill(MqttQoS.EXACTLY_ONCE));
    }
}
