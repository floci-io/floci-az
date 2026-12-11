package io.floci.az.services.web;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.docker.ContainerBuilder;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.core.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.az.core.docker.ContainerSpec;
import io.floci.az.core.docker.ContainerStorageHelper;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Runs each hosted site's container through the shared Docker lifecycle infrastructure. A site's container starts on
 * the first request to its host, not when the site is written, so an ARM PUT never waits on an image pull. A request
 * that finds the container gone, or started from settings the site no longer has, starts it again.
 */
@ApplicationScoped
public class WebSiteRuntimeManager {

    private static final Logger LOG = Logger.getLogger(WebSiteRuntimeManager.class);
    private static final String SERVICE_TOKEN = "appservice";
    /** The path App Service's warmup requests, so a site's own logs show the same probe there as in Azure. */
    static final String WARMUP_PATH = "/robots933456.txt";
    /** The app setting App Service reads for how long a container has to start, in seconds. */
    static final String START_TIME_LIMIT_SETTING = "WEBSITES_CONTAINER_START_TIME_LIMIT";
    private static final long MIN_START_TIME_LIMIT = 10;
    private static final long MAX_START_TIME_LIMIT = 1800;

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final EmulatorConfig config;
    private final WebSitePackageStore packages;
    private final WebSitePackageSource packageSource;
    private final HttpClient warmup = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofMillis(500))
        .build();
    private final Map<String, SiteRuntime> runtimes = new ConcurrentHashMap<>();
    /**
     * One lock per site, so a site's container starting does not hold up requests to the others. Kept after the site
     * is deleted: a request waiting on a removed lock could otherwise start the container beside one on a new lock.
     */
    private final Map<String, Object> siteLocks = new ConcurrentHashMap<>();

    @Inject
    public WebSiteRuntimeManager(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                                 EmulatorConfig config, WebSitePackageStore packages,
                                 WebSitePackageSource packageSource) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.config = config;
        this.packages = packages;
        this.packageSource = packageSource;
    }

    /**
     * The endpoint the site's container serves on, starting it when it is not running as the site's settings describe.
     * {@code current} reads the site again once the site's lock is held, so a request that waited behind a DELETE, a
     * stop or newer settings acts on the site as it is now, not as it was when the request arrived.
     *
     * @param current the site and the container it runs now; empty when it no longer runs one
     * @return the endpoint, or empty when {@code current} found no container to run, whose container is then stopped
     * @throws RuntimeException when the container cannot be started or does not accept connections in time
     */
    public Optional<EndpointInfo> endpoint(ArmResourceId siteId, Supplier<Optional<Launch>> current) {
        String key = key(siteId);
        synchronized (lock(key)) {
            Optional<Launch> launch = current.get();
            if (launch.isEmpty()) {
                stopLocked(key, siteId);
                return Optional.empty();
            }
            HostedSite site = launch.get().site();
            WebSiteContainer container = launch.get().container();
            SiteRuntime running = runtimes.get(key);
            if (running != null && running.container().equals(container) && isReachable(running.endpoint(), 250)) {
                return Optional.of(running.endpoint());
            }
            if (running != null) {
                runtimes.remove(key);
                lifecycleManager.stopAndRemove(running.containerId(), null);
                LOG.infov("Stopped App Service site {0} to start it with its current settings", site.name());
            }
            SiteRuntime started = start(site, container);
            runtimes.put(key, started);
            return Optional.of(started.endpoint());
        }
    }

    /** Stops the site's container, if one runs: the site was deleted, stopped or no longer names an image. */
    public void stop(ArmResourceId siteId) {
        String key = key(siteId);
        synchronized (lock(key)) {
            stopLocked(key, siteId);
        }
    }

    /** Stops every site's container, each under its site's lock so none is started beside the sweep. */
    @PreDestroy
    public void stopAll() {
        List.copyOf(runtimes.keySet()).forEach(key -> {
            synchronized (lock(key)) {
                SiteRuntime running = runtimes.remove(key);
                if (running != null) {
                    lifecycleManager.stopAndRemove(running.containerId(), null);
                }
            }
        });
    }

    private void stopLocked(String key, ArmResourceId siteId) {
        SiteRuntime running = runtimes.remove(key);
        if (running != null) {
            lifecycleManager.stopAndRemove(running.containerId(), null);
            LOG.infov("Stopped App Service site {0}", siteId.name());
        }
    }

    private Object lock(String key) {
        return siteLocks.computeIfAbsent(key, ignored -> new Object());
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
        ContainerSpec spec = builder.build();
        String containerId = lifecycleManager.create(spec);
        EndpointInfo endpoint;
        try {
            if (container.deploymentId() != null) {
                copyPackage(site, container.deploymentId(), containerId);
            } else if (container.packageUrl() != null) {
                copyPackageFrom(site, container.packageUrl(), containerId);
            }
            endpoint = lifecycleManager.startCreated(containerId, spec).getEndpoint(container.port());
            waitUntilReady(site, endpoint);
        } catch (RuntimeException e) {
            lifecycleManager.stopAndRemove(containerId, null);
            throw e;
        }
        LOG.infof("Started App Service site %s from %s on port %d", site.name(), container.image(),
            container.port());
        return new SiteRuntime(containerId, container, endpoint);
    }

    /**
     * Fetches the zip {@code WEBSITE_RUN_FROM_PACKAGE} names and streams it into {@code /home/site/wwwroot} of the
     * created container, as App Service fetches it each time the site starts. The fetched package is kept only while
     * it is copied. A message names the URL without its query, which holds a SAS token when there is one.
     */
    private void copyPackageFrom(HostedSite site, String url, String containerId) {
        String fetchId = WebSitePackageStore.FETCHED_PREFIX + UUID.randomUUID().toString().replace("-", "");
        try {
            try (InputStream zip = packageSource.open(url)) {
                packages.save(site.id(), fetchId, zip);
            } catch (WebSitePackageStore.InvalidPackageException e) {
                throw new IllegalStateException("The package WEBSITE_RUN_FROM_PACKAGE names is not usable: "
                    + e.getMessage(), e);
            } catch (IOException e) {
                throw new IllegalStateException("Could not fetch the package WEBSITE_RUN_FROM_PACKAGE names: "
                    + e.getMessage(), e);
            }
            try (InputStream tar = packages.open(site.id(), fetchId)) {
                lifecycleManager.copyArchiveToContainer(containerId, tar);
            } catch (IOException e) {
                throw new IllegalStateException("Could not read the fetched package: " + e.getMessage(), e);
            }
        } finally {
            packages.remove(site.id(), fetchId);
        }
    }

    /** Streams the deployment's package into {@code /home/site/wwwroot} of the created, not yet started, container. */
    private void copyPackage(HostedSite site, String deploymentId, String containerId) {
        if (!packages.exists(site.id(), deploymentId)) {
            throw new IllegalStateException("The package of deployment " + deploymentId + " is no longer on disk; "
                + "deploy the site again");
        }
        try (InputStream tar = packages.open(site.id(), deploymentId)) {
            lifecycleManager.copyArchiveToContainer(containerId, tar);
        } catch (IOException e) {
            throw new IllegalStateException("Could not read the package of deployment " + deploymentId + ": "
                + e.getMessage(), e);
        }
    }

    /**
     * Waits for the container to answer HTTP, as App Service warms a site up: a {@code GET} of
     * {@value #WARMUP_PATH}, which any response, of any status, passes. A TCP connection alone does not: Docker's
     * port publishing accepts connections before the app inside listens.
     */
    private void waitUntilReady(HostedSite site, EndpointInfo endpoint) {
        Duration timeout = startTimeLimit(site);
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (answersHttp(endpoint)) {
                return;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for App Service site " + site.name(), e);
            }
        }
        throw new IllegalStateException("App Service site '" + site.name() + "' did not answer HTTP on port "
            + endpoint.port() + " within " + timeout.toSeconds() + " seconds; set WEBSITES_PORT to the port the "
            + "container listens on, or " + START_TIME_LIMIT_SETTING + " to give it longer to start");
    }

    /**
     * How long the site has to answer its warmup: its {@value #START_TIME_LIMIT_SETTING} app setting, in seconds,
     * held to App Service's 10 to 1800 on Linux, else {@code start-timeout-seconds}. A build run at start, with
     * {@code SCM_DO_BUILD_DURING_DEPLOYMENT}, counts against it.
     */
    static Duration startTimeLimit(HostedSite site, int defaultSeconds) {
        String value = site.appSettings().get(START_TIME_LIMIT_SETTING);
        if (value != null) {
            try {
                return Duration.ofSeconds(Math.clamp(Long.parseLong(value.trim()), MIN_START_TIME_LIMIT,
                    MAX_START_TIME_LIMIT));
            } catch (NumberFormatException ignored) {
                LOG.warnv("App Service site {0}: ignoring {1}={2}, which is not a number of seconds", site.name(),
                    START_TIME_LIMIT_SETTING, value);
            }
        }
        return Duration.ofSeconds(defaultSeconds);
    }

    private Duration startTimeLimit(HostedSite site) {
        return startTimeLimit(site, config.services().appService().startTimeoutSeconds());
    }

    private boolean answersHttp(EndpointInfo endpoint) {
        try {
            URI uri = new URI("http", null, endpoint.host(), endpoint.port(), WARMUP_PATH, null, null);
            // Any status passes, so the answer is in as soon as its headers are: the body is not waited for, as a
            // request's timeout stops at the headers and a body that never ends would hold the site's lock.
            HttpResponse<InputStream> response = warmup.send(
                HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(2)).GET().build(),
                HttpResponse.BodyHandlers.ofInputStream());
            response.body().close();
            return true;
        } catch (IOException | URISyntaxException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for an App Service site to answer", e);
        }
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

    /** A site and the container it runs, as its ARM state reads now. */
    record Launch(HostedSite site, WebSiteContainer container) {
    }

    private record SiteRuntime(String containerId, WebSiteContainer container, EndpointInfo endpoint) {
    }
}
