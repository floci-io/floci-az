package io.floci.az.services.iothub.mqtt;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.ServiceHealth;
import io.floci.az.core.docker.ArtemisJavaArgs;
import io.floci.az.core.docker.ContainerBuilder;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.core.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.az.core.docker.ContainerSpec;
import io.floci.az.core.docker.ContainerStorageHelper;
import io.floci.az.services.iothub.IotHubIngress;
import io.floci.az.services.iothub.IotHubRef;
import io.floci.az.services.servicebus.ArtemisReadinessProbe;
import io.floci.az.services.servicebus.ServiceBusNamespaceManager;
import io.floci.core.docker.CurrentContainerNetworkResolver;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs one Artemis broker per IoT hub when MQTT ingress is on, and the consumer that takes its telemetry.
 *
 * <p>A hub's broker starts when the hub is created, or at boot for a hub persistence kept, and stops when the hub
 * is deleted. Starting pulls the image the first time, so it runs in the background: a hub's PUT does not wait
 * for it. One thread does every start and stop, in the order they were asked for, so a hub deleted while its
 * broker starts has it stopped right after. A broker that fails to start is reported by {@code /health} and does
 * not fail the hub; the hub's next PUT, or the next device that connects to it, starts it again. A broker whose
 * container has gone is started again when a device cannot reach it.
 *
 * <p>Telemetry a broker holds when it stops is lost: a hub's broker starts afresh, without the journal of the
 * last one.
 */
@ApplicationScoped
public class IotHubBrokerManager implements ServiceHealth {

    private static final Logger LOG = Logger.getLogger(IotHubBrokerManager.class);
    /**
     * How long a container Docker did not confirm removed waits before its removal is tried again: doubled after each
     * round that leaves one, up to {@link #MAX_REMOVAL_RETRY_SECONDS}, as each failure logs a WARN.
     */
    static final long REMOVAL_RETRY_SECONDS = 30;
    static final long MAX_REMOVAL_RETRY_SECONDS = 600;
    private static final String SERVICE_TOKEN = "iothub";
    private static final String OWNER_CONTAINER_LABEL = "floci_owner_container";
    private static final int READINESS_TIMEOUT_SECONDS = 90;
    private static final String INSTANCE = "/var/lib/artemis-instance";
    private static final String EXTENSION_PATH = INSTANCE + "/lib/floci-az-artemis-extension.jar";

    /**
     * A hub's running broker.
     *
     * @param hub         the hub incarnation it serves
     * @param containerId the broker's container
     * @param mqtt        where floci-az reaches its plaintext MQTT acceptor
     * @param amqp        where floci-az reaches its AMQP acceptor
     * @param secret      what floci-az's sessions carry; the broker refuses every other client
     */
    public record Broker(IotHubRef hub, String containerId, EndpointInfo mqtt, EndpointInfo amqp, String secret) {
        @Override
        public String toString() {
            return "Broker[" + hub.name() + ", mqtt=" + mqtt + ", amqp=" + amqp + "]";
        }
    }

    private record Running(Broker broker, IotHubTelemetryConsumer consumer) {
    }

    private final EmulatorConfig config;
    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final CurrentContainerNetworkResolver currentContainerResolver;
    private final IotHubBrokerConfigGenerator configGenerator;
    private final IotHubIngress ingress;
    private final SecureRandom random = new SecureRandom();

    /** Running brokers by hub name: hub names are unique across the clouds. */
    private final Map<String, Running> brokers = new ConcurrentHashMap<>();
    private final Map<String, String> startFailures = new ConcurrentHashMap<>();
    /**
     * Hub incarnations with a start asked for and not yet run, so repeated asks queue one start. Deleting a hub
     * withdraws its queued starts, so a hub recreated before they run queues its own.
     */
    private final Set<IotHubRef> pendingStarts = ConcurrentHashMap.newKeySet();
    /**
     * The container of the broker being started, until it is recorded or removed; shutdown removes it. A start whose
     * cleanup failed leaves it set, so shutdown tries again.
     */
    private volatile String startingContainer;
    /**
     * The containers of stopped brokers that Docker did not confirm removed: the hub name by container ID, so two of
     * one hub name are both kept. Each later start, stop and shutdown tries them again, and so does a background retry
     * while any remain ({@link #REMOVAL_RETRY_SECONDS}); {@link #problems()} lists them until they are gone, so a
     * failed removal does not lose the only record of the container.
     */
    private final Map<String, String> unremoved = new ConcurrentHashMap<>();
    /** Whether a retry of {@link #unremoved} is queued, so at most one is. */
    private final AtomicBoolean removalRetryQueued = new AtomicBoolean();
    /** The wait before the next background retry; back to {@link #REMOVAL_RETRY_SECONDS} once none remain. */
    private volatile long removalRetrySeconds = REMOVAL_RETRY_SECONDS;
    private final ExecutorService lifecycle = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "iothub-broker-lifecycle");
        thread.setDaemon(true);
        return thread;
    });

    @Inject
    public IotHubBrokerManager(EmulatorConfig config, ContainerBuilder containerBuilder,
                               ContainerLifecycleManager lifecycleManager,
                               CurrentContainerNetworkResolver currentContainerResolver,
                               IotHubBrokerConfigGenerator configGenerator, IotHubIngress ingress) {
        this.config = config;
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.currentContainerResolver = currentContainerResolver;
        this.configGenerator = configGenerator;
        this.ingress = ingress;
    }

    /** Whether hubs get brokers: IoT Hub and its MQTT ingress are both on. */
    public boolean enabled() {
        return config.services().iothub().enabled() && config.services().iothub().mqtt().enabled();
    }

    /**
     * Starts the broker of a hub just created or updated, in the background, unless it is running or about to
     * start: an update retries a broker that failed to start.
     */
    public Future<?> hubWritten(IotHubRef hub) {
        if (!enabled() || !pendingStarts.add(hub)) {
            return CompletableFuture.completedFuture(null);
        }
        return lifecycle.submit(() -> {
            if (pendingStarts.remove(hub)) {
                start(hub);
            }
        });
    }

    /**
     * Called when a device cannot connect to {@code hub} through its broker: one that failed to start is started
     * again, and one whose container has stopped is replaced.
     */
    public void brokerUnavailable(IotHubRef hub) {
        if (!enabled()) {
            return;
        }
        Running running = brokers.get(hub.name());
        if (running == null) {
            if (startFailures.containsKey(hub.name())) {
                hubWritten(hub);
            }
            return;
        }
        if (!pendingStarts.add(hub)) {
            return;
        }
        lifecycle.submit(() -> {
            if (!pendingStarts.remove(hub)) {
                return;
            }
            Running current = brokers.get(hub.name());
            if (current == null || !current.broker().hub().equals(hub)
                    || lifecycleManager.isContainerRunning(current.broker().containerId())) {
                return;
            }
            LOG.warnv("The MQTT broker of IoT hub ''{0}'' is no longer running; starting it again", hub.name());
            stop(hub.name());
            start(hub);
        });
    }

    /** Stops the broker of a hub just deleted, after any start still under way. */
    public Future<?> hubDeleted(String hubName) {
        if (!enabled()) {
            return CompletableFuture.completedFuture(null);
        }
        pendingStarts.removeIf(hub -> hub.name().equalsIgnoreCase(hubName));
        return lifecycle.submit(() -> stop(hubName));
    }

    /** Stops every broker, as {@code POST /_floci/state/reset} forgets every hub. */
    public Future<?> allHubsDeleted() {
        if (!enabled()) {
            return CompletableFuture.completedFuture(null);
        }
        pendingStarts.clear();
        return lifecycle.submit(this::stopAll);
    }

    /** The broker of {@code hubName}, once it is ready. */
    public Optional<Broker> broker(String hubName) {
        return Optional.ofNullable(brokers.get(hubName)).map(Running::broker);
    }

    @Override
    public Map<String, String> problems() {
        Map<String, String> problems = new TreeMap<>();
        startFailures.forEach((hub, message) -> problems.put("iothub/" + hub,
                "The MQTT broker of IoT hub '" + hub + "' failed to start: " + message));
        unremoved.forEach((container, hub) -> problems.put("iothub/" + hub + "/" + container,
                "The container " + container + " of the stopped MQTT broker of IoT hub '" + hub
                        + "' could not be removed"));
        return problems;
    }

    public int reapOrphanedContainers() {
        int removed = lifecycleManager.removeOrphanedContainers(containerName(""),
                ContainerStorageHelper.defaultLabels(config), OWNER_CONTAINER_LABEL);
        Map<String, String> anyHub = new LinkedHashMap<>(ContainerStorageHelper.defaultLabels(config));
        anyHub.remove("floci_namespace");
        anyHub.put(ContainerStorageHelper.SERVICE_LABEL, SERVICE_TOKEN);
        return removed + lifecycleManager.removeExitedContainersWithMissingOwner(anyHub, OWNER_CONTAINER_LABEL);
    }

    private void start(IotHubRef hub) {
        removeUnremoved();
        Running existing = brokers.get(hub.name());
        if (existing != null) {
            if (existing.broker().hub().equals(hub)) {
                return;
            }
            stop(hub.name());
        }
        String containerName = containerName(hub.name());
        startingContainer = containerName;
        LOG.infov("Starting the MQTT broker of IoT hub ''{0}''", hub.name());
        String containerId = null;
        IotHubTelemetryConsumer consumer = null;
        String secret = newSecret();
        boolean settled = false;
        try {
            if (!lifecycleManager.removeIfExistsAndConfirm(containerName)) {
                throw new IllegalStateException("Could not remove stale container " + containerName);
            }
            ContainerBuilder.Builder broker = containerBuilder.newContainer(config.services().iothub().mqtt().artemisImage())
                    .withName(containerName)
                    .withEnv("ANONYMOUS_LOGIN", "true")
                    // broker.xml is replaced, so disk tuning only delays readiness.
                    .withEnv("EXTRA_ARGS", "--no-autotune")
                    .withLabels(containerLabels(hub.name()))
                    // Only floci-az reaches these: the MQTT port trusts the user name the front door checked, and
                    // the AMQP port serves every device's telemetry.
                    .withLoopbackDynamicPort(IotHubBrokerConfigGenerator.MQTT_PORT)
                    .withLoopbackDynamicPort(IotHubBrokerConfigGenerator.AMQP_PORT)
                    .withDockerNetwork(config.docker().network())
                    .withLogRotation();
            config.services().iothub().mqtt().artemisHeap()
                    .ifPresent(heap -> broker.withEnv("JAVA_ARGS", ArtemisJavaArgs.withHeap(heap)));
            ContainerSpec spec = broker.build();
            containerId = lifecycleManager.create(spec);
            // One upload, not one per file: the instance directory is the image's volume, and Podman hides a file
            // under it from the second upload on (see ContainerLifecycleManager.copyFilesToContainer).
            Map<String, byte[]> files = new LinkedHashMap<>();
            files.put(INSTANCE + "/etc-override/broker.xml", configGenerator
                    .generate(hub.name(), config.services().iothub().mqtt().maxPendingBytes(), secret)
                    .getBytes(StandardCharsets.UTF_8));
            files.put(INSTANCE + "/etc-override/log4j2.properties",
                    IotHubBrokerConfigGenerator.LOG4J2_PROPERTIES.getBytes(StandardCharsets.UTF_8));
            files.put(EXTENSION_PATH, extensionJar());
            lifecycleManager.copyFilesToContainer(containerId, files);

            ContainerLifecycleManager.ContainerInfo info = lifecycleManager.startCreated(containerId, spec);
            EndpointInfo mqtt = info.getEndpoint(IotHubBrokerConfigGenerator.MQTT_PORT);
            EndpointInfo amqp = info.getEndpoint(IotHubBrokerConfigGenerator.AMQP_PORT);
            // Artemis opens its acceptors together, once the broker is up.
            ArtemisReadinessProbe.awaitAmqp(amqp, READINESS_TIMEOUT_SECONDS);

            consumer = new IotHubTelemetryConsumer(hub, amqp.host(), amqp.port(), secret, ingress);
            consumer.start();
            brokers.put(hub.name(), new Running(new Broker(hub, containerId, mqtt, amqp, secret), consumer));
            settled = true;
            startFailures.remove(hub.name());
            LOG.infov("IoT hub ''{0}'' MQTT broker ready: mqtt:{1}", hub.name(), mqtt);
        } catch (RuntimeException e) {
            LOG.errorf(e, "Could not start the MQTT broker of IoT hub '%s'", hub.name());
            startFailures.put(hub.name(), rootMessage(e));
            if (consumer != null) {
                consumer.stop();
            }
            // Shutdown interrupts a start under way, and an interrupted thread cannot reach Docker (its channel
            // closes with ClosedByInterruptException): the cleanup runs with the interrupt cleared, which is then
            // restored for the executor.
            boolean interrupted = Thread.interrupted();
            settled = removeQuietly(containerId != null ? containerId : containerName);
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        } finally {
            if (settled) {
                startingContainer = null;
            }
        }
    }

    /** A broker's secret: 32 random bytes, so a client that reaches its ports cannot guess it. */
    private String newSecret() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private void stop(String hubName) {
        startFailures.remove(hubName);
        Running running = brokers.remove(hubName);
        if (running == null) {
            removeUnremoved();
            return;
        }
        running.consumer().stop();
        String containerId = running.broker().containerId();
        lifecycleManager.stopAndRemove(containerId, null);
        if (removeQuietly(containerId)) {
            LOG.infov("Stopped the MQTT broker of IoT hub ''{0}''", hubName);
        } else {
            unremoved.put(containerId, hubName);
            LOG.warnv("Stopped the MQTT broker of IoT hub ''{0}'', but could not remove its container {1}; removal"
                    + " is tried again in the background and on each broker start or stop", hubName, containerId);
        }
        removeUnremoved();
    }

    /** Tries again to remove the containers of stopped brokers that Docker did not confirm removed. */
    private void removeUnremoved() {
        unremoved.keySet().removeIf(this::removeQuietly);
        if (unremoved.isEmpty()) {
            removalRetrySeconds = REMOVAL_RETRY_SECONDS;
        }
        queueRemovalRetry();
    }

    /**
     * Queues one more {@link #removeUnremoved()} on the lifecycle thread while containers remain, after
     * {@link #removalRetrySeconds}, which it then doubles up to {@link #MAX_REMOVAL_RETRY_SECONDS}, so a container that becomes removable later is removed, and {@code /health} recovers,
     * with no hub write to prompt it. Docker is never called from {@link #problems()}.
     */
    private void queueRemovalRetry() {
        if (unremoved.isEmpty() || lifecycle.isShutdown() || !removalRetryQueued.compareAndSet(false, true)) {
            return;
        }
        long delay = removalRetrySeconds;
        removalRetrySeconds = Math.min(delay * 2, MAX_REMOVAL_RETRY_SECONDS);
        CompletableFuture.delayedExecutor(delay, TimeUnit.SECONDS).execute(() -> {
            try {
                lifecycle.execute(() -> {
                    removalRetryQueued.set(false);
                    removeUnremoved();
                });
            } catch (RejectedExecutionException shutDown) {
                // floci-az is stopping: shutdown removes what it can itself.
                removalRetryQueued.set(false);
            }
        });
    }

    private void stopAll() {
        for (String hub : List.copyOf(brokers.keySet())) {
            try {
                stop(hub);
            } catch (RuntimeException e) {
                LOG.warnf(e, "Could not stop the MQTT broker of IoT hub '%s'", hub);
            }
        }
        startFailures.clear();
        removeUnremoved();
    }

    @PreDestroy
    void shutdown() {
        lifecycle.shutdownNow();
        try {
            lifecycle.awaitTermination(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        String starting = startingContainer;
        if (starting != null) {
            removeQuietly(starting);
        }
        stopAll();
    }

    /** Whether {@code containerIdOrName} is gone. */
    private boolean removeQuietly(String containerIdOrName) {
        try {
            return lifecycleManager.removeIfExistsAndConfirm(containerIdOrName);
        } catch (RuntimeException cleanupFailure) {
            LOG.warnv("Could not remove the IoT Hub broker container {0}: {1}", containerIdOrName,
                    cleanupFailure.getMessage());
            return false;
        }
    }

    String containerName(String hubName) {
        return ContainerStorageHelper.dockerName(config, "iothub-" + hubName);
    }

    private Map<String, String> containerLabels(String hubName) {
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.resourceIdentityLabels(
                SERVICE_TOKEN, hubName, null, null, null));
        currentContainerResolver.resolveContainerId()
                .ifPresent(ownerId -> labels.put(OWNER_CONTAINER_LABEL, ownerId));
        return labels;
    }

    /** The extension jar the Event Hubs and Service Bus brokers load too; it holds the IoT Hub plugin. */
    private static byte[] extensionJar() {
        String resource = ServiceBusNamespaceManager.ARTEMIS_EXTENSION_RESOURCE;
        try (InputStream stream = IotHubBrokerManager.class.getResourceAsStream(resource)) {
            if (stream == null) {
                throw new IllegalStateException("Embedded Artemis resource not found: " + resource);
            }
            return stream.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read embedded Artemis resource: " + resource, e);
        }
    }

    private static String rootMessage(Throwable error) {
        Throwable root = error;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        String message = root.getMessage();
        return root.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
    }

    /** Waits until every start and stop asked for so far has run; tests use it to wait for a hub's broker. */
    public void awaitIdle(Duration timeout) throws Exception {
        lifecycle.submit(() -> { }).get(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }
}
