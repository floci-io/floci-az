package io.floci.az.core.docker;

import io.floci.az.config.EmulatorConfig;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Says once at startup whether {@code floci-az.docker.publish-loopback} took effect.
 *
 * <p>An unrecognised value for the boolean setting reads as {@code false}, and a remote Docker daemon
 * ignores it, so in both cases sidecar ports are still published on every interface. Logging the
 * outcome lets an operator who meant to restrict them see whether they are.</p>
 */
@ApplicationScoped
public class PublishLoopbackAdvisor {

    private static final Logger LOG = Logger.getLogger(PublishLoopbackAdvisor.class);

    /** What {@code publish-loopback} does on this daemon. */
    enum Outcome { OFF, LOOPBACK, REMOTE_DAEMON }

    private final EmulatorConfig config;

    @Inject
    public PublishLoopbackAdvisor(EmulatorConfig config) {
        this.config = config;
    }

    void onStart(@Observes StartupEvent event) {
        switch (outcome()) {
            case LOOPBACK -> LOG.info("Sidecar port mappings use host address 127.0.0.1 "
                    + "(FLOCI_AZ_DOCKER_PUBLISH_LOOPBACK).");
            case REMOTE_DAEMON -> LOG.warn("FLOCI_AZ_DOCKER_PUBLISH_LOOPBACK is set, but the Docker daemon is "
                    + "remote, whose loopback floci-az cannot reach, so sidecar ports are published on every "
                    + "interface as usual.");
            case OFF -> { }
        }
    }

    Outcome outcome() {
        if (!config.docker().publishLoopback()) {
            return Outcome.OFF;
        }
        boolean localDaemon = ContainerLifecycleManager.isLocalSocket(DockerClientProducer.resolveEffectiveDockerHost(
                config.docker().dockerHost(), System.getenv("DOCKER_HOST")));
        return localDaemon ? Outcome.LOOPBACK : Outcome.REMOTE_DAEMON;
    }
}
