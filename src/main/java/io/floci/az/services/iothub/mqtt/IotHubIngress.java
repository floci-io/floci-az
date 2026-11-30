package io.floci.az.services.iothub.mqtt;

/**
 * Where a hub's accepted telemetry goes once floci-az has taken it from the hub's broker: message routing, once it
 * is served.
 *
 * <p>The device has its PUBACK already. A message is settled on the broker once {@link #accept} returns, and
 * offered again when it throws, so an implementation may see a message twice, as an Azure route may.
 */
public interface IotHubIngress {

    /** Takes one message; throws to have it offered again later. */
    void accept(IotHubTelemetry telemetry) throws Exception;
}
