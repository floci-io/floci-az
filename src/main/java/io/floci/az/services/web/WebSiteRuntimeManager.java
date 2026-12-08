package io.floci.az.services.web;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.docker.ContainerBuilder;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.core.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.az.core.docker.ContainerStorageHelper;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runs each hosted site's container through the shared Docker lifecycle infrastructure. A site's container starts on
 * the first request to its host, not when the site is written, so an ARM PUT never waits on an image pull. A request
 * that finds the container gone, or started from settings the site no longer has, starts it again.
 */
@ApplicationScoped
public class WebSiteRuntimeManager {

    private static final Logger LOG = Logger.getLogger(WebSiteRuntimeManager.class);
    private static final String SERVICE_TOKEN = "appservice";

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final EmulatorConfig config;
    private final Map<String, SiteRuntime> runtimes = new ConcurrentHashMap<>();
    /**
     * One lock per site, so a site's container starting does not hold up requests to the others. Kept after the site
     * is deleted: a request waiting on a removed lock could otherwise start the container beside one on a new lock.
     */
    private final Map<String, Object> siteLocks = new ConcurrentHashMap<>();

    @Inject
    public WebSiteRuntimeManager(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                                 EmulatorConfig config) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.config = config;
    }

    /**
     * The endpoint {@code container} serves {@code site} on, starting it when it is not running as specified.
     *
     * @throws RuntimeException when the container cannot be started or does not accept connections in time
     */
    public EndpointInfo endpoint(HostedSite site, WebSiteContainer container) {
        String key = key(site.id());
        synchronized (siteLocks.computeIfAbsent(key, ignored -> new Object())) {
            SiteRuntime running = runtimes.get(key);
            if (running != null && running.container().equals(container) && isReachable(running.endpoint(), 250)) {
                return running.endpoint();
            }
            if (running != null) {
                runtimes.remove(key);
                lifecycleManager.stopAndRemove(running.containerId(), null);
                LOG.infov("Stopped App Service site {0} to start it with its current settings", site.name());
            }
            SiteRuntime started = start(site, container);
            runtimes.put(key, started);
            return started.endpoint();
        }
    }

    /** Stops the site's container, if one runs: the site was deleted. */
    public void stop(ArmResourceId siteId) {
        String key = key(siteId);
        synchronized (siteLocks.computeIfAbsent(key, ignored -> new Object())) {
            SiteRuntime running = runtimes.remove(key);
            if (running != null) {
                lifecycleManager.stopAndRemove(running.containerId(), null);
                LOG.infov("Stopped App Service site {0}", siteId.name());
            }
        }
    }

    @PreDestroy
    public void stopAll() {
        runtimes.keySet().forEach(key -> {
            SiteRuntime running = runtimes.remove(key);
            if (running != null) {
                lifecycleManager.stopAndRemove(running.containerId(), null);
            }
        });
    }

    private SiteRuntime start(HostedSite site, WebSiteContainer container) {
        String containerName = containerName(site);
        lifecycleManager.removeIfExists(containerName);
        ContainerBuilder.Builder builder = containerBuilder.newContainer(container.image())
            .withName(containerName)
            .withEnv(container.environment())
            .withLabels(ContainerStorageHelper.resourceIdentityLabels(SERVICE_TOKEN, site.id().id(),
                site.id().subscriptionId(), site.id().resourceGroup(), site.location()))
            .withDockerNetwork(config.services().dockerNetwork())
            .withDynamicPort(container.port())
            .withEmbeddedDns()
            .withLogRotation();
        if (!container.command().isEmpty()) {
            builder.withCmd(container.command());
        }
        ContainerLifecycleManager.ContainerInfo info = lifecycleManager.createAndStart(builder.build());
        EndpointInfo endpoint = info.getEndpoint(container.port());
        try {
            waitUntilReady(site, endpoint);
        } catch (RuntimeException e) {
            lifecycleManager.stopAndRemove(info.containerId(), null);
            throw e;
        }
        LOG.infof("Started App Service site %s from %s on port %d", site.name(), container.image(),
            container.port());
        return new SiteRuntime(info.containerId(), container, endpoint);
    }

    private void waitUntilReady(HostedSite site, EndpointInfo endpoint) {
        Duration timeout = Duration.ofSeconds(config.services().appService().startTimeoutSeconds());
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (isReachable(endpoint, 500)) {
                return;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for App Service site " + site.name(), e);
            }
        }
        throw new IllegalStateException("App Service site '" + site.name() + "' did not accept connections on port "
            + endpoint.port() + " within " + timeout.toSeconds() + " seconds; set WEBSITES_PORT to the port the "
            + "container listens on");
    }

    private static boolean isReachable(EndpointInfo endpoint, int timeoutMillis) {
        if (endpoint == null) {
            return false;
        }
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(endpoint.host(), endpoint.port()), timeoutMillis);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * {@code app-{site}-{hash of the id}}: a site name is unique only within its cloud, so the id keeps two clouds'
     * sites of one name apart.
     */
    private String containerName(HostedSite site) {
        String name = site.name().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_.-]", "-");
        if (name.length() > 40) {
            name = name.substring(0, 40);
        }
        return ContainerStorageHelper.dockerName(config,
            "app-" + name + "-" + Integer.toHexString(key(site.id()).hashCode()));
    }

    private static String key(ArmResourceId siteId) {
        return siteId.id().toLowerCase(Locale.ROOT);
    }

    private record SiteRuntime(String containerId, WebSiteContainer container, EndpointInfo endpoint) {
    }
}
