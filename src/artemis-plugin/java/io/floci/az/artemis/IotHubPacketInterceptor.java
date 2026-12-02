package io.floci.az.artemis;

import io.netty.handler.codec.mqtt.MqttConnectVariableHeader;
import io.netty.handler.codec.mqtt.MqttMessage;
import io.netty.handler.codec.mqtt.MqttPublishMessage;
import io.netty.handler.codec.mqtt.MqttQoS;
import io.netty.handler.codec.mqtt.MqttSubscribeMessage;
import io.netty.handler.codec.mqtt.MqttTopicSubscription;
import org.apache.activemq.artemis.api.core.RoutingType;
import org.apache.activemq.artemis.api.core.SimpleString;
import org.apache.activemq.artemis.core.config.WildcardConfiguration;
import org.apache.activemq.artemis.core.protocol.mqtt.MQTTInterceptor;
import org.apache.activemq.artemis.core.protocol.mqtt.MQTTUtil;
import org.apache.activemq.artemis.core.server.ActiveMQServer;
import org.apache.activemq.artemis.core.server.Queue;
import org.apache.activemq.artemis.core.server.impl.AddressInfo;
import org.apache.activemq.artemis.spi.core.protocol.RemotingConnection;
import org.apache.activemq.artemis.utils.CompositeAddress;

import java.util.Set;
import java.util.function.Function;

/**
 * Disconnects a device that sends a QoS 2 message, or whose MQTT SUBSCRIBE would read a queue it did not make. An
 * interceptor's refusal closes the connection.
 *
 * <p>IoT Hub does not support QoS 2 messages: it closes the connection on a QoS 2 PUBLISH. Artemis would accept one,
 * so it is refused here, before the broker sees it. A CONNECT whose will message is QoS 2 is refused too: the broker
 * publishes the will itself when the connection drops, so no PUBLISH would pass through here.
 *
 * <p>IotHubTelemetryPlugin refuses (SUBACK {@code 0x80}) a subscription whose queue the broker creates, but MQTT
 * creates no queue when one is already there: it reuses the queue named {@code {clientId}.{address}}, and on an
 * anycast address it binds the address's own queue. A device {@code iothub} subscribing to {@code telemetry}, or any
 * device subscribing to {@code iothub/telemetry}, would otherwise read the hub's telemetry queue. Refusing once the
 * queue is found is too late: MQTT deletes the queue it found when its consumer fails. So such a subscription is
 * stopped here, before Artemis looks the queue up.
 *
 * <p>A shared subscription ({@code $share/{group}/...}) is stopped too, as its group, not the client ID, names its
 * queue. IoT Hub supports neither.
 */
public class IotHubPacketInterceptor implements MQTTInterceptor {

    @Override
    public boolean intercept(MqttMessage packet, RemotingConnection connection) {
        if (packet instanceof MqttPublishMessage) {
            return packet.fixedHeader().qosLevel() != MqttQoS.EXACTLY_ONCE;
        }
        if (packet.variableHeader() instanceof MqttConnectVariableHeader connect) {
            return !connect.isWillFlag() || connect.willQos() != MqttQoS.EXACTLY_ONCE.value();
        }
        if (!(packet instanceof MqttSubscribeMessage subscribe)) {
            return true;
        }
        ActiveMQServer server = IotHubTelemetryPlugin.server();
        String clientId = connection == null ? null : connection.getClientID();
        if (server == null || clientId == null) {
            return false;
        }
        WildcardConfiguration wildcards = server.getConfiguration().getWildcardConfiguration();
        Function<SimpleString, SimpleString> queueAddress = name -> {
            Queue queue = server.locateQueue(name);
            return queue == null ? null : queue.getAddress();
        };
        Function<SimpleString, Set<RoutingType>> routingTypes = address -> {
            AddressInfo info = server.getAddressInfo(address);
            return info == null ? null : info.getRoutingTypes();
        };
        for (MqttTopicSubscription subscription : subscribe.payload().topicSubscriptions()) {
            if (!allowed(subscription.topicFilter(), clientId, wildcards, queueAddress, routingTypes)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether {@code topicFilter} leads MQTT to a queue it creates, which IotHubTelemetryPlugin then checks, or to
     * the device's own subscription queue made earlier.
     *
     * @param queueAddress the address of the existing queue of a name, or null when there is none
     * @param routingTypes the routing types of an existing address, or null when there is none
     */
    static boolean allowed(String topicFilter, String clientId, WildcardConfiguration wildcards,
                           Function<SimpleString, SimpleString> queueAddress,
                           Function<SimpleString, Set<RoutingType>> routingTypes) {
        String topic = CompositeAddress.extractAddressName(topicFilter);
        if (MQTTUtil.isSharedSubscription(topic)) {
            return false;
        }
        String address = MQTTUtil.getCoreAddressFromMqttTopic(topic, wildcards);
        String queue = MQTTUtil.getCoreQueueFromMqttTopic(topic, clientId, wildcards);
        SimpleString existing = queueAddress.apply(SimpleString.of(queue));
        if (existing != null) {
            return existing.toString().equals(address) && IotHubTelemetryPlugin.ownSubscription(queue, address);
        }
        Set<RoutingType> routing = routingTypes.apply(SimpleString.of(address));
        return routing == null || routing.contains(RoutingType.MULTICAST);
    }
}
