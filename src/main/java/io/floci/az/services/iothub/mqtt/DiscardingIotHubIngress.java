package io.floci.az.services.iothub.mqtt;

import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

/**
 * The ingress while no routing is served: a message is taken and dropped, as an Azure hub with no route and no
 * reachable built-in endpoint would leave it unread. Payloads are never logged.
 */
@DefaultBean
@ApplicationScoped
public class DiscardingIotHubIngress implements IotHubIngress {

    private static final Logger LOG = Logger.getLogger(DiscardingIotHubIngress.class);

    @Override
    public void accept(IotHubTelemetry telemetry) {
        LOG.debugv("IoT hub {0}: took a {1}-byte message from device {2}; no route serves it",
                telemetry.hub().name(), telemetry.body().length, telemetry.deviceId());
    }
}
