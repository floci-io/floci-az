package io.floci.az.services.iothub.mqtt;

/**
 * Where a hub's accepted telemetry goes: message routing ({@code IotHubRouter}). Messages come from the hub's broker,
 * once floci-az has taken them, and from the HTTPS device endpoint.
 *
 * <p>An MQTT device has its PUBACK already: a message is settled on the broker once {@link #accept} returns, and
 * offered again when it throws. An HTTPS device is answered with an error when it throws, and sends again. Either
 * way an implementation may see a message twice, as an Azure route may.
 */
public interface IotHubIngress {

    /** Takes one message; throws to have it offered again later. */
    void accept(IotHubTelemetry telemetry) throws Exception;
}
