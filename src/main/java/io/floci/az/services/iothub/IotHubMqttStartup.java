package io.floci.az.services.iothub;

import io.floci.az.services.iothub.mqtt.IotHubBrokerManager;
import io.floci.az.services.iothub.mqtt.IotHubMqttFrontDoor;
import io.floci.az.services.iothub.mqtt.IotHubRef;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Starts MQTT ingress when it is on: the brokers of the hubs persistence kept, and the TLS port devices connect
 * to. A hub created later gets its broker from {@link IotHubArmService}. Nothing here fails the boot: a broker or a
 * port that does not start is reported by {@code /health}.
 */
@ApplicationScoped
public class IotHubMqttStartup {

    private static final Logger LOG = Logger.getLogger(IotHubMqttStartup.class);

    private final IotHubBrokerManager brokers;
    private final IotHubArmService arm;
    private final IotHubMqttFrontDoor frontDoor;

    @Inject
    public IotHubMqttStartup(IotHubBrokerManager brokers, IotHubArmService arm, IotHubMqttFrontDoor frontDoor) {
        this.brokers = brokers;
        this.arm = arm;
        this.frontDoor = frontDoor;
    }

    void onStart(@Observes StartupEvent event) {
        if (!brokers.enabled()) {
            return;
        }
        try {
            int reaped = brokers.reapOrphanedContainers();
            if (reaped > 0) {
                LOG.infov("Removed {0} orphaned IoT Hub broker container(s)", reaped);
            }
        } catch (RuntimeException e) {
            LOG.errorf(e, "Could not reap orphaned IoT Hub broker containers");
        }
        for (IotHubRef hub : arm.storedHubs()) {
            brokers.hubWritten(hub);
        }
        frontDoor.start();
    }
}
