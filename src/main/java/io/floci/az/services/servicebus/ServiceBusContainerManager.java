package io.floci.az.services.servicebus;

import io.floci.az.config.EmulatorConfig;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Lifecycle manager for Service Bus sidecar containers.
 *
 * When {@code mocked = false}, a namespace starts on its first entity-management
 * call -- not on boot. Namespaces can also be started explicitly via
 * PUT /{account}-servicebus/namespaces/{ns}. All running namespaces are stopped on shutdown.
 *
 * <p>When {@code mocked = true}, no container is started and the namespace is management-plane
 * state only: there is no AMQP data plane.
 */
@ApplicationScoped
public class ServiceBusContainerManager {

    private static final Logger LOG = Logger.getLogger(ServiceBusContainerManager.class);

    private final EmulatorConfig config;
    private final ServiceBusNamespaceManager namespaceManager;
    private final ServiceBusTopologyLoader topologyLoader;

    @Inject
    public ServiceBusContainerManager(EmulatorConfig config,
                                       ServiceBusNamespaceManager namespaceManager,
                                       ServiceBusTopologyLoader topologyLoader) {
        this.config = config;
        this.namespaceManager = namespaceManager;
        this.topologyLoader = topologyLoader;
    }

    void onStart(@Observes StartupEvent ev) {
        EmulatorConfig.ServiceBusConfig sb = config.services().serviceBus();
        if (!sb.enabled()) {
            return;
        }
        boolean mocked = sb.mocked();
        if (mocked) {
            LOG.info("Service Bus service mocked — skipping container startup");
        } else {
            warnOnImageMismatch(sb.artemisImage());
            try {
                int reaped = namespaceManager.reapOrphanedContainers();
                if (reaped > 0) {
                    LOG.infov("Removed {0} orphaned Service Bus container(s)", reaped);
                }
            } catch (Exception e) {
                LOG.errorf(e, "Could not reap orphaned Service Bus containers");
            }
        }

        if (loadTopology()) {
            if (sb.startOnBoot()) {
                LOG.info("Service Bus topology file takes precedence over start-on-boot");
            }
            return;
        }

        if (sb.startOnBoot()) {
            if (mocked) {
                namespaceManager.startMockedNamespace(ServiceBusNamespaceManager.DEFAULT_NAMESPACE);
            } else {
                try {
                    namespaceManager.startNamespace(
                            ServiceBusNamespaceManager.DEFAULT_NAMESPACE,
                            sb.amqpPort(), sb.amqpTlsPort());
                } catch (Exception e) {
                    LOG.errorf(e, "Could not start the default Service Bus namespace on boot");
                    namespaceManager.recordStartFailure(ServiceBusNamespaceManager.DEFAULT_NAMESPACE, e);
                }
            }
        } else if (!mocked) {
            LOG.info("Service Bus service enabled — namespace starts on first entity management call");
        }
    }

    private boolean loadTopology() {
        try {
            return topologyLoader.load();
        } catch (Exception e) {
            LOG.errorf(e, "Could not load the Service Bus topology file");
            return false;
        }
    }

    @PreDestroy
    void onStop() {
        if (!config.services().serviceBus().enabled()) {
            return;
        }
        try {
            namespaceManager.shutdownAll();
        } catch (Exception e) {
            LOG.warnf(e, "Error stopping Service Bus namespace containers");
        }
    }

    private static void warnOnImageMismatch(String image) {
        ArtemisPatchVersions.imageMismatchWarning("floci-az.services.service-bus.artemis-image", image)
                .ifPresent(LOG::warn);
    }
}
