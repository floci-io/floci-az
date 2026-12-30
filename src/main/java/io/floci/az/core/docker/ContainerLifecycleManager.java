package io.floci.az.core.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ConnectToNetworkCmd;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.LogContainerCmd;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Mount;
import com.github.dockerjava.api.model.MountType;
import com.github.dockerjava.api.model.Ports;
import com.github.dockerjava.core.command.WaitContainerResultCallback;
import io.floci.az.config.EmulatorConfig;
import io.floci.core.docker.ContainerDetector;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.jboss.logging.Logger;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Manages Docker container lifecycle operations including create, start, stop, remove,
 * and volume management. Consolidates common container management patterns used across
 * floci-az services.
 *
 * <p>Shared code: other Floci emulators have their own copy. Replace this one when floci-core has it, see
 * <a href="https://github.com/floci-io/floci-core/issues/48">floci-core#48</a>.
 */
@ApplicationScoped
public class ContainerLifecycleManager {

    private static final Logger LOG = Logger.getLogger(ContainerLifecycleManager.class);

    /** Docker's built-in network modes, none of which resolves container names. */
    private static final Set<String> BUILT_IN_NETWORKS = Set.of("bridge", "default", "host", "none");

    /** The host address a loopback-only port is published on. */
    private static final String LOOPBACK = "127.0.0.1";

    private final DockerClient dockerClient;
    private final ImageCacheService imageCacheService;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;

    /** Volumes whose shared-ownership root has already been initialised this process (run-once guard). */
    private final ConcurrentHashMap<String, Boolean> initializedSharedVolumes = new ConcurrentHashMap<>();

    /** The Docker daemon's hostname for published-mode endpoints; resolved once, on first use. */
    private volatile String daemonHost;
    private volatile Boolean connectsAtPublishedPorts;

    @Inject
    public ContainerLifecycleManager(DockerClient dockerClient,
                                     ImageCacheService imageCacheService,
                                     ContainerDetector containerDetector,
                                     EmulatorConfig config) {
        this.dockerClient = dockerClient;
        this.imageCacheService = imageCacheService;
        this.containerDetector = containerDetector;
        this.config = config;
    }

    /**
     * Creates and immediately starts a container. Delegates to
     * {@link #create} and {@link #startCreated}. Suitable when no
     * filesystem modifications are needed between creation and start.
     *
     * @param spec the container specification
     * @return information about the created container including resolved endpoints
     */
    public ContainerInfo createAndStart(ContainerSpec spec) {
        String containerId = create(spec);
        try {
            return startCreated(containerId, spec);
        } catch (Exception e) {
            // A failed start (e.g. host-port conflict) must not leak the created
            // container: retrying callers would accumulate Created containers and
            // fixed-name callers would hit name conflicts on the next attempt.
            removeIfExists(containerId);
            throw e;
        }
    }

    /**
     * Creates a container without starting it. Use {@link #startCreated} to
     * start it after any pre-start setup (e.g. copying files into the
     * container filesystem).
     *
     * @param spec the container specification
     * @return the container ID
     */
    /**
     * Ensures an image is present locally, pulling it once if not.
     *
     * <p>{@link #create} does this anyway; callers use it directly when they need the pull to
     * happen at a specific point, for example before reserving a host port so a slow pull does
     * not hold the reservation.
     */
    public void ensureImageAvailable(String image) {
        imageCacheService.ensureImageExists(image);
    }

    public String create(ContainerSpec spec) {
        LOG.debugv("Creating container: image={0}, name={1}", spec.image(), spec.name());

        imageCacheService.ensureImageExists(spec.image());

        HostConfig hostConfig = buildHostConfig(spec);

        CreateContainerCmd createCmd = dockerClient.createContainerCmd(spec.image())
                .withHostConfig(hostConfig);

        if (spec.name() != null) createCmd.withName(spec.name());
        if (spec.user() != null && !spec.user().isBlank()) createCmd.withUser(spec.user());
        if (spec.env() != null && !spec.env().isEmpty()) createCmd.withEnv(spec.env());
        // An empty list is meaningful: it clears the image's own CMD, which a caller that sets
        // only an entrypoint needs (Docker appends the inherited CMD as arguments otherwise).
        if (spec.cmd() != null) createCmd.withCmd(spec.cmd());
        if (spec.entrypoint() != null && !spec.entrypoint().isEmpty())
            createCmd.withEntrypoint(spec.entrypoint());
        if (spec.workingDir() != null && !spec.workingDir().isBlank())
            createCmd.withWorkingDir(spec.workingDir());
        if (spec.exposedPorts() != null && !spec.exposedPorts().isEmpty()) {
            ExposedPort[] exposed = spec.exposedPorts().stream()
                    .map(ExposedPort::tcp)
                    .toArray(ExposedPort[]::new);
            createCmd.withExposedPorts(exposed);
        }
        createCmd.withLabels(mergedLabels(spec.labels()));
        if (takesNetworkAliases(spec) && joinsNetworkAtCreate(spec)) {
            // docker-java files these under hostConfig's network mode. A container that publishes ports from
            // the host joins its network after start instead, and the connect carries the aliases.
            createCmd.withAliases(spec.networkAliases());
        }

        CreateContainerResponse response = createCmd.exec();
        String containerId = response.getId();
        LOG.infov("Created container {0} (name={1})", containerId, spec.name());
        return containerId;
    }

    /**
     * Starts a previously created container and resolves its endpoints.
     *
     * @param containerId the container ID returned by {@link #create}
     * @param spec the original spec (needed for network and endpoint resolution)
     * @return information about the running container including resolved endpoints
     */
    public ContainerInfo startCreated(String containerId, ContainerSpec spec) {
        dockerClient.startContainerCmd(containerId).exec();
        LOG.infov("Started container {0}", containerId);

        if (spec.networkMode() != null && !spec.networkMode().isBlank()
                && spec.hasPortBindings() && !containerDetector.isRunningInContainer()) {
            try {
                ConnectToNetworkCmd connect = dockerClient.connectToNetworkCmd()
                        .withContainerId(containerId)
                        .withNetworkId(spec.networkMode());
                if (takesNetworkAliases(spec)) {
                    connect.withContainerNetwork(new ContainerNetwork().withAliases(spec.networkAliases()));
                }
                connect.exec();
                LOG.debugv("Connected container {0} to network {1}", containerId, spec.networkMode());
            } catch (Exception e) {
                LOG.warnv("Could not connect container {0} to network {1}: {2}",
                        containerId, spec.networkMode(), e.getMessage());
            }
        }

        return resolveContainerInfo(containerId, spec);
    }

    /** Returns IP addresses assigned to a container's Docker network namespace. */
    public List<String> containerAddresses(String containerId) {
        try {
            InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
            if (inspect.getNetworkSettings() == null) {
                return List.of();
            }
            Map<String, ContainerNetwork> networks = inspect.getNetworkSettings().getNetworks();
            if (networks == null || networks.isEmpty()) {
                return List.of();
            }
            List<String> addresses = new ArrayList<>();
            for (ContainerNetwork network : networks.values()) {
                if (network.getIpAddress() != null && !network.getIpAddress().isBlank()) {
                    addresses.add(network.getIpAddress());
                }
                if (network.getGlobalIPv6Address() != null && !network.getGlobalIPv6Address().isBlank()) {
                    addresses.add(network.getGlobalIPv6Address());
                }
            }
            return List.copyOf(addresses);
        } catch (NotFoundException e) {
            LOG.debugv("Container {0} disappeared before its addresses could be inspected", containerId);
            return List.of();
        } catch (RuntimeException e) {
            LOG.warnv("Could not inspect Docker addresses for container {0}: {1}",
                    containerId, e.getMessage());
            return List.of();
        }
    }

    /**
     * Returns IP addresses for running containers carrying every required label. Aliased keys
     * match on the new key or, when it is absent, its legacy alias; see {@link #hasRequiredLabels}.
     */
    public List<String> runningContainerAddresses(Map<String, String> requiredLabels) {
        try {
            return dockerClient.listContainersCmd().withShowAll(false).exec().stream()
                    .filter(container -> hasRequiredLabels(container, requiredLabels))
                    .flatMap(container -> containerAddresses(container.getId()).stream())
                    .distinct()
                    .toList();
        } catch (RuntimeException e) {
            LOG.warnv("Could not inspect running Docker containers by label: {0}", e.getMessage());
            return List.of();
        }
    }

    /** Tests whether an IP literal exactly matches one of the supplied IP literals. */
    public static boolean matchesAnyAddress(String address, Collection<String> addresses) {
        if (address == null || address.isBlank()) {
            return false;
        }
        try {
            byte[] candidate = InetAddress.getByName(address).getAddress();
            for (String expected : addresses) {
                if (Arrays.equals(candidate, InetAddress.getByName(expected).getAddress())) {
                    return true;
                }
            }
        } catch (UnknownHostException e) {
            return false;
        }
        return false;
    }

    /**
     * Stops and removes a container, closing any associated log stream.
     *
     * @param containerId the container ID to stop and remove
     * @param logStream optional log stream to close (may be null)
     */
    public void stopAndRemove(String containerId, Closeable logStream) {
        LOG.infov("Stopping container {0}", containerId);

        if (logStream != null) {
            try { logStream.close(); } catch (Exception e) {
                LOG.debugv("Error closing log stream: {0}", e.getMessage());
            }
        }

        try {
            dockerClient.stopContainerCmd(containerId).withTimeout(5).exec();
        } catch (NotFoundException e) {
            LOG.debugv("Container {0} not found (already removed)", containerId);
            return;
        } catch (Exception e) {
            LOG.warnv("Error stopping container {0}: {1}", containerId, e.getMessage());
        }

        try {
            forceRemove(containerId);
            LOG.debugv("Removed container {0}", containerId);
        } catch (NotFoundException ignored) {
        } catch (Exception e) {
            LOG.warnv("Error removing container {0}: {1}", containerId, e.getMessage());
        }
    }

    /**
     * Force-removes a container together with its anonymous volumes. Images such as Artemis
     * declare a {@code VOLUME}, so Docker creates an anonymous volume per container; without
     * {@code withRemoveVolumes(true)} that volume outlives the container and leaks disk on every
     * start. Named volumes are never removed by this flag, so persistent storage is unaffected.
     */
    private void forceRemove(String containerIdOrName) {
        dockerClient.removeContainerCmd(containerIdOrName).withForce(true).withRemoveVolumes(true).exec();
    }

    /**
     * Creates a named volume if it does not already exist. Idempotent — safe to call on every
     * container start. Labels the volume {@code floci=true} and {@code floci_emulator=floci-az}
     * so both {@code docker volume prune --filter label=floci=true} (all emulators) and
     * {@code --filter label=floci_emulator=floci-az} (this emulator only) work.
     */
    public void ensureVolume(String volumeName) {
        if (!volumeExists(volumeName)) {
            dockerClient.createVolumeCmd()
                    .withName(volumeName)
                    .withLabels(ContainerStorageHelper.defaultLabels(config))
                    .exec();
            LOG.debugv("Created volume {0}", volumeName);
        }
    }

    /**
     * Ensures the named volume exists (see {@link #ensureVolume}) and, when POSIX ownership is
     * requested, initialises the volume root once so shared-file-storage semantics hold. A Docker
     * named volume is created {@code root:root 0755}, so a container whose image runs as a
     * non-root {@code USER} cannot create files on it. This chowns/chmods the mount root inside a
     * short-lived helper container. A 4-digit octal {@code rootPermissions} (e.g. {@code "2775"})
     * carries the setgid bit, so subdirectories inherit the owner gid.
     *
     * <p>The initialisation runs at most once per volume name per process. When no ownership is
     * configured (all of {@code ownerUid}/{@code ownerGid}/{@code rootPermissions} empty) this
     * degrades to a plain {@link #ensureVolume}, so the default behaviour is unchanged.
     *
     * @param volumeName      the named volume
     * @param ownerUid        owner uid for the volume root
     * @param ownerGid        owner gid for the volume root
     * @param rootPermissions octal permissions for the volume root (e.g. {@code "0777"}); empty skips init
     * @param initImage       lightweight image used for the one-off chown/chmod helper
     */
    public void ensureSharedVolume(String volumeName, OptionalInt ownerUid, OptionalInt ownerGid,
                                   Optional<String> rootPermissions, String initImage) {
        ensureVolume(volumeName);
        if (rootPermissions.isEmpty() && ownerUid.isEmpty() && ownerGid.isEmpty()) {
            return;
        }
        // Owner uid and gid are only meaningful together; reject a partial ownership config
        // rather than emitting a malformed `chown uid:` (whose trailing colon makes chown
        // resolve the login group and fail in busybox for an unknown uid).
        if (ownerUid.isPresent() != ownerGid.isPresent()) {
            throw new IllegalArgumentException(
                    "shared-volume owner-uid and owner-gid must be set together");
        }
        // Validate before splicing into the helper's `sh -c` (^[0-7]{3,4}$), so a typo can't
        // produce a mangled script that soft-fails.
        rootPermissions.ifPresent(p -> {
            if (!p.matches("^[0-7]{3,4}$")) {
                throw new IllegalArgumentException(
                        "shared-volume root-permissions must be 3-4 octal digits (e.g. \"0777\","
                                + " or \"2775\" for setgid): " + p);
            }
        });
        // computeIfAbsent runs the one-off init under a per-volume lock, so a concurrent launch for
        // the same volume waits for it to finish rather than mounting a still root:root 0755 root.
        // Returning null on failure leaves the volume unmemoised, so the next launch retries.
        initializedSharedVolumes.computeIfAbsent(volumeName, k -> {
            try {
                initSharedVolumeRoot(volumeName, ownerUid, ownerGid, rootPermissions, initImage);
                return Boolean.TRUE;
            } catch (RuntimeException e) {
                LOG.warnv("Failed to initialise shared volume {0} ownership: {1}", volumeName, e.getMessage());
                return null;
            }
        });
    }

    private void initSharedVolumeRoot(String volumeName, OptionalInt ownerUid, OptionalInt ownerGid,
                                      Optional<String> rootPermissions, String initImage) {
        String mount = "/floci-shared-volume";
        StringBuilder script = new StringBuilder();
        // ownerUid and ownerGid are validated to be present together by the caller, so the chown
        // always has both operands (no trailing colon). setgid is expressed via a 4-digit octal
        // rootPermissions (e.g. "2775").
        if (ownerUid.isPresent() && ownerGid.isPresent()) {
            script.append("chown ").append(ownerUid.getAsInt()).append(':').append(ownerGid.getAsInt())
                    .append(' ').append(mount).append(" && ");
        }
        rootPermissions.ifPresent(p -> script.append("chmod ").append(p).append(' ').append(mount).append(" && "));
        script.append("true");

        String image = (initImage != null && !initImage.isBlank()) ? initImage : "busybox:stable";
        imageCacheService.ensureImageExists(image);

        HostConfig hostConfig = HostConfig.newHostConfig().withMounts(List.of(
                new Mount().withType(MountType.VOLUME).withSource(volumeName).withTarget(mount)));
        CreateContainerResponse created = dockerClient.createContainerCmd(image)
                .withHostConfig(hostConfig)
                .withCmd("sh", "-c", script.toString())
                .withLabels(mergedLabels(null))
                .exec();
        String helperId = created.getId();
        try {
            dockerClient.startContainerCmd(helperId).exec();
            Integer status = dockerClient.waitContainerCmd(helperId)
                    .exec(new WaitContainerResultCallback())
                    .awaitStatusCode(60, TimeUnit.SECONDS);
            if (status == null || status != 0) {
                // Throw so the caller leaves the volume unmemoised and retries on the next launch,
                // rather than leaving it root:root 0755 with no further attempt.
                throw new IllegalStateException("shared-volume init for " + volumeName
                        + " exited with status " + status + " (cmd: " + script + ")");
            }
            LOG.infov("Initialised shared volume {0} root (cmd: {1})", volumeName, script);
        } finally {
            try {
                forceRemove(helperId);
            } catch (Exception e) {
                // best-effort cleanup of the one-off helper
                LOG.debugv("Could not remove shared-volume init helper {0}: {1}", helperId, e.getMessage());
            }
        }
    }

    /**
     * Default emulator labels merged with per-spec labels (spec labels win on collision), plus
     * the legacy alias of every aliased resource-identity key the spec sets.
     */
    private Map<String, String> mergedLabels(Map<String, String> specLabels) {
        Map<String, String> labels = ContainerStorageHelper.defaultLabels(config);
        if (specLabels != null) {
            labels.putAll(specLabels);
        }
        return ContainerStorageHelper.withLegacyAliases(labels);
    }

    /**
     * Removes a named Docker volume, ignoring errors if it does not exist or is still in use.
     */
    public void removeVolume(String volumeName) {
        try {
            dockerClient.removeVolumeCmd(volumeName).exec();
            LOG.debugv("Removed volume {0}", volumeName);
        } catch (NotFoundException ignored) {
        } catch (Exception e) {
            LOG.warnv("Error removing volume {0}: {1}", volumeName, e.getMessage());
        }
    }

    /**
     * Finds an existing container by name.
     *
     * @param name the container name to search for
     * @return the container if found
     */
    public Optional<Container> findByName(String name) {
        try {
            List<Container> containers = dockerClient.listContainersCmd().withShowAll(true).exec();
            for (Container c : containers) {
                String[] names = c.getNames();
                if (names == null) continue;
                for (String n : names) {
                    // Docker prefixes names with /
                    if (n.equals("/" + name) || n.equals(name)) return Optional.of(c);
                }
            }
        } catch (Exception e) {
            LOG.debugv("Error searching for container {0}: {1}", name, e.getMessage());
        }
        return Optional.empty();
    }

    /**
     * Adopts an existing container, starting it if stopped.
     * Useful for services that reuse containers across restarts.
     *
     * @param containerId the container ID to adopt
     * @param ports the container ports to resolve endpoints for
     * @return information about the adopted container
     */
    public ContainerInfo adopt(String containerId, List<Integer> ports) {
        LOG.infov("Adopting existing container {0}", containerId);

        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        boolean running = Boolean.TRUE.equals(inspect.getState().getRunning());

        if (!running) {
            dockerClient.startContainerCmd(containerId).exec();
            LOG.infov("Started adopted container {0}", containerId);
            inspect = dockerClient.inspectContainerCmd(containerId).exec();
        }

        Map<Integer, EndpointInfo> endpoints = new HashMap<>();
        Map<Integer, Integer> publishedHostPorts = new HashMap<>();
        for (int port : ports) {
            endpoints.put(port, resolveEndpoint(inspect, port));
            OptionalInt published = readPublishedHostPort(inspect, port);
            if (published.isPresent()) {
                publishedHostPorts.put(port, published.getAsInt());
            }
        }

        return new ContainerInfo(containerId, endpoints, publishedHostPorts);
    }

    /**
     * Reads the host port a container's internal port is published on, independent of
     * whether floci-az itself runs inside a container. Unlike {@link #resolveEndpoint}, which
     * switches to container IP and internal port in container mode, this always reads the port
     * binding, for URIs consumed by the host-side Docker daemon.
     */
    private static OptionalInt readPublishedHostPort(InspectContainerResponse inspect, int containerPort) {
        if (inspect.getNetworkSettings() == null || inspect.getNetworkSettings().getPorts() == null) {
            return OptionalInt.empty();
        }
        Map<ExposedPort, Ports.Binding[]> bindings = inspect.getNetworkSettings().getPorts().getBindings();
        Ports.Binding[] binding = bindings == null ? null : bindings.get(ExposedPort.tcp(containerPort));
        if (binding == null || binding.length == 0 || binding[0].getHostPortSpec() == null) {
            return OptionalInt.empty();
        }
        try {
            return OptionalInt.of(Integer.parseInt(binding[0].getHostPortSpec()));
        } catch (NumberFormatException e) {
            LOG.debugv("Unparseable host port binding for container port {0}: {1}",
                    String.valueOf(containerPort), binding[0].getHostPortSpec());
            return OptionalInt.empty();
        }
    }

    /**
     * Removes a container by name if it exists. Useful for cleaning up stale containers
     * from previous runs before creating a new one.
     *
     * @param name the container name to remove
     */
    public void removeIfExists(String name) {
        tryRemoveIfExists(name);
    }

    /**
     * Force-removes a container and reports whether it is now absent. Unlike the ordinary
     * best-effort cleanup path, callers can use this result before reusing host resources.
     */
    public boolean removeIfExistsAndConfirm(String name) {
        try {
            forceRemove(name);
            LOG.infov("Removed stale container {0}", name);
            return true;
        } catch (NotFoundException ignored) {
            return true;
        } catch (Exception e) {
            LOG.warnv("Could not confirm removal of container {0}: {1}", name, e.getMessage());
            return false;
        }
    }

    private boolean tryRemoveIfExists(String name) {
        try {
            forceRemove(name);
            LOG.infov("Removed stale container {0}", name);
            return true;
        } catch (NotFoundException ignored) {
            return false;
        } catch (Exception e) {
            LOG.debugv("Could not remove container {0}: {1}", name, e.getMessage());
            return false;
        }
    }

    /**
     * Removes containers whose owning emulator container no longer exists or is stopped. Name and
     * emulator-label checks constrain the candidates; an explicit owner label proves whether each
     * matching sidecar is orphaned. Ownerless legacy containers and containers whose owner cannot
     * be inspected are left untouched because they cannot be removed safely.
     *
     * @return the number of orphaned containers successfully removed
     */
    public int removeOrphanedContainers(
            String namePrefix, Map<String, String> requiredLabels, String ownerLabel) {
        List<Container> containers = dockerClient.listContainersCmd().withShowAll(true).exec();
        int removed = 0;
        for (Container container : containers) {
            if (hasNamePrefix(container, namePrefix)
                    && hasRequiredLabels(container, requiredLabels)
                    && ownerIsStoppedOrMissing(container, ownerLabel)
                    && tryRemoveIfExists(container.getId())) {
                removed++;
            }
        }
        return removed;
    }

    private static boolean hasNamePrefix(Container container, String namePrefix) {
        String[] names = container.getNames();
        if (names == null) {
            return false;
        }
        for (String name : names) {
            String normalized = name.startsWith("/") ? name.substring(1) : name;
            if (normalized.startsWith(namePrefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Matches every required label, reading aliased keys new-first with the legacy fallback. A
     * container whose new and legacy keys disagree never matches, whether or not that key is
     * required (orphan cleanup requires only the base labels): it is left alone and logged.
     */
    private static boolean hasRequiredLabels(
            Container container, Map<String, String> requiredLabels) {
        Map<String, String> labels = container.getLabels();
        if (labels == null) {
            return false;
        }
        for (String aliasedKey : ContainerStorageHelper.legacyLabelAliases().keySet()) {
            if (ContainerStorageHelper.legacyAliasDisagrees(labels, aliasedKey)) {
                LOG.warnv("Container {0} carries label {1} and its legacy alias with different values;"
                        + " leaving it alone", container.getId(), aliasedKey);
                return false;
            }
        }
        for (Map.Entry<String, String> required : requiredLabels.entrySet()) {
            if (!required.getValue().equals(ContainerStorageHelper.labelValue(labels, required.getKey()))) {
                return false;
            }
        }
        return true;
    }

    private boolean ownerIsStoppedOrMissing(Container container, String ownerLabel) {
        Map<String, String> labels = container.getLabels();
        String ownerId = labels == null ? null : labels.get(ownerLabel);
        if (ownerId == null || ownerId.isBlank()) {
            return false;
        }
        try {
            InspectContainerResponse owner = dockerClient.inspectContainerCmd(ownerId).exec();
            return owner.getState() != null && !Boolean.TRUE.equals(owner.getState().getRunning());
        } catch (NotFoundException e) {
            return true;
        } catch (Exception e) {
            LOG.warnv("Could not inspect owner container {0}; skipping orphan cleanup: {1}",
                    ownerId, e.getMessage());
            return false;
        }
    }

    /**
     * Removes exited containers whose owner container no longer exists, whatever resource namespace
     * they were created under. An owner killed while stopping its sidecars cannot remove them, and
     * an emulator started under another namespace never matches them in
     * {@link #removeOrphanedContainers}. Only exited containers with an explicit owner label that
     * Docker reports as missing are removed, and without force, so a running sidecar or one whose
     * owner still exists (or cannot be inspected) is never touched.
     *
     * @return the number of containers successfully removed
     */
    public int removeExitedContainersWithMissingOwner(
            Map<String, String> requiredLabels, String ownerLabel) {
        List<Container> containers = dockerClient.listContainersCmd().withShowAll(true).exec();
        int removed = 0;
        for (Container container : containers) {
            if ("exited".equals(container.getState())
                    && hasRequiredLabels(container, requiredLabels)
                    && ownerIsMissing(container, ownerLabel)
                    && tryRemoveExited(container.getId())) {
                removed++;
            }
        }
        return removed;
    }

    private boolean ownerIsMissing(Container container, String ownerLabel) {
        Map<String, String> labels = container.getLabels();
        String ownerId = labels == null ? null : labels.get(ownerLabel);
        if (ownerId == null || ownerId.isBlank()) {
            return false;
        }
        try {
            dockerClient.inspectContainerCmd(ownerId).exec();
            return false;
        } catch (NotFoundException e) {
            return true;
        } catch (Exception e) {
            LOG.warnv("Could not inspect owner container {0}; leaving exited container {1}: {2}",
                    ownerId, container.getId(), e.getMessage());
            return false;
        }
    }

    private boolean tryRemoveExited(String containerId) {
        try {
            dockerClient.removeContainerCmd(containerId).withRemoveVolumes(true).exec();
            LOG.infov("Removed exited container {0} whose owner no longer exists", containerId);
            return true;
        } catch (NotFoundException ignored) {
            return false;
        } catch (Exception e) {
            LOG.warnv("Could not remove exited container {0}: {1}", containerId, e.getMessage());
            return false;
        }
    }

    /** Starts a previously-created (stopped) container in place, without removing it. */
    public void start(String containerId) {
        try {
            dockerClient.startContainerCmd(containerId).exec();
            LOG.infov("Started container {0}", containerId);
        } catch (NotFoundException e) {
            LOG.warnv("Container {0} not found; cannot start", containerId);
        } catch (Exception e) {
            LOG.warnv("Error starting container {0}: {1}", containerId, e.getMessage());
        }
    }

    /** Stops a running container without removing it, so it can be started again later. */
    public void stop(String containerId, int timeoutSeconds) {
        try {
            dockerClient.stopContainerCmd(containerId).withTimeout(timeoutSeconds).exec();
            LOG.infov("Stopped container {0}", containerId);
        } catch (NotFoundException e) {
            LOG.debugv("Container {0} not found (already stopped/removed)", containerId);
        } catch (Exception e) {
            LOG.warnv("Error stopping container {0}: {1}", containerId, e.getMessage());
        }
    }

    /** Restarts a container in place (stop + start), keeping it for further use. */
    public void restart(String containerId, int timeoutSeconds) {
        try {
            dockerClient.restartContainerCmd(containerId).withTimeout(timeoutSeconds).exec();
            LOG.infov("Restarted container {0}", containerId);
        } catch (NotFoundException e) {
            LOG.warnv("Container {0} not found; cannot restart", containerId);
        } catch (Exception e) {
            LOG.warnv("Error restarting container {0}: {1}", containerId, e.getMessage());
        }
    }

    /**
     * Returns whether the container is currently running. A missing container is treated as
     * not-running; any other Docker error (e.g. an inspect timeout under daemon overload) is also
     * treated as not-running, so a hung/dead container is not reused — a false negative merely
     * triggers a clean cold-start, which is far cheaper than blocking until an invocation timeout.
     *
     * @param containerId the container ID to inspect
     * @return true only if the container exists and is reported as running; false on any error
     */
    public boolean isContainerRunning(String containerId) {
        try {
            InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
            return Boolean.TRUE.equals(inspect.getState().getRunning());
        } catch (NotFoundException e) {
            return false;
        } catch (Exception e) {
            // Treat an inspect failure/timeout as NOT running. Under Docker-daemon overload,
            // returning true here would let callers "reuse" dead/hung containers, so the
            // invocation blocked until its timeout every time. A false negative merely
            // triggers a clean cold-start, which is far cheaper than a hang.
            LOG.warnv("Liveness check failed for container {0}; treating as not running: {1}",
                    containerId, e.getMessage());
            return false;
        }
    }

    /** Whether a container exists and runs, kept apart from "Docker could not say". */
    public enum ContainerPresence { RUNNING, STOPPED, ABSENT, UNKNOWN }

    /**
     * The container's presence. Unlike {@link #isContainerRunning}, an inspect that fails for any reason other
     * than a missing container is {@link ContainerPresence#UNKNOWN}, so a caller that recreates a gone
     * container does not replace a healthy one during a daemon hiccup.
     */
    public ContainerPresence presence(String containerId) {
        try {
            InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
            InspectContainerResponse.ContainerState state = inspect.getState();
            return state != null && Boolean.TRUE.equals(state.getRunning())
                    ? ContainerPresence.RUNNING : ContainerPresence.STOPPED;
        } catch (NotFoundException e) {
            return ContainerPresence.ABSENT;
        } catch (Exception e) {
            LOG.debugv("Could not inspect container {0}: {1}", containerId, e.getMessage());
            return ContainerPresence.UNKNOWN;
        }
    }

    /** Runtime state of a container, read via inspect. */
    public record ContainerStateInfo(String status, Integer exitCode, String startedAt, String finishedAt) {
        public boolean isRunning() {
            return "running".equalsIgnoreCase(status);
        }
    }

    /**
     * Reads a container's runtime state (status, exit code, start/finish timestamps).
     * Empty when the container does not exist or the inspect fails — callers can then report
     * an honest unknown state instead of a stale one.
     */
    public Optional<ContainerStateInfo> containerState(String containerId) {
        try {
            InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
            InspectContainerResponse.ContainerState state = inspect.getState();
            Long exitCode = state.getExitCodeLong();
            return Optional.of(new ContainerStateInfo(
                    state.getStatus(),
                    exitCode == null ? null : exitCode.intValue(),
                    state.getStartedAt(),
                    state.getFinishedAt()));
        } catch (NotFoundException e) {
            return Optional.empty();
        } catch (Exception e) {
            LOG.debugv("Could not inspect container {0}: {1}", containerId, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Resolves the endpoint (host and port) to connect to a specific container port.
     *
     * @param containerId the container ID
     * @param containerPort the container port to resolve
     * @return the endpoint information
     */
    public EndpointInfo resolveEndpoint(String containerId, int containerPort) {
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        return resolveEndpoint(inspect, containerPort, null);
    }

    /**
     * Returns the underlying DockerClient for operations not covered by this manager.
     * Prefer using manager methods when available.
     */
    public DockerClient getDockerClient() {
        return dockerClient;
    }

    /** Result of a command executed inside a running container. */
    public record ExecResult(int exitCode, String output) {

        /**
         * False when the wait ran out with the command still running. It was not stopped, so its
         * effect is unknown and may still land: a caller must not read that as a failure.
         */
        public boolean finished() {
            return exitCode != UNFINISHED_EXIT_CODE;
        }
    }

    /** Reported when the command has no exit code yet; a real exit code is never negative. */
    private static final int UNFINISHED_EXIT_CODE = -1;

    /**
     * Runs a command inside a running container and waits up to 60 seconds for it to finish;
     * check {@link ExecResult#finished()} when the command changes state.
     * The command is passed as an argv array directly to the container runtime — no shell
     * is involved, so arguments need no shell quoting.
     */
    public ExecResult execInContainer(String containerId, String... cmd) {
        return execInContainer(containerId, List.of(), cmd);
    }

    /**
     * Like {@link #execInContainer(String, String...)}, with extra {@code NAME=value} environment
     * entries for the exec'd process only. Use it for secrets the command reads from its
     * environment, so they never appear in the argv.
     */
    public ExecResult execInContainer(String containerId, List<String> env, String... cmd) {
        return exec(containerId, env, Duration.ofSeconds(60), cmd);
    }

    /**
     * Like {@link #execInContainer(String, String...)}, but waits no longer than {@code wait} for the command, for a
     * caller that polls. The result is unfinished when the wait runs out.
     */
    public ExecResult execInContainerWithin(Duration wait, String containerId, String... cmd) {
        return exec(containerId, List.of(), wait, cmd);
    }

    private ExecResult exec(String containerId, List<String> env, Duration wait, String... cmd) {
        try {
            String execId = dockerClient.execCreateCmd(containerId)
                    .withCmd(cmd)
                    .withEnv(env)
                    .withAttachStdout(true)
                    .withAttachStderr(true)
                    .exec()
                    .getId();

            StringBuilder output = new StringBuilder();
            dockerClient.execStartCmd(execId)
                    .exec(new ResultCallback.Adapter<Frame>() {
                        @Override
                        public void onNext(Frame frame) {
                            output.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
                        }
                    })
                    .awaitCompletion(wait.toMillis(), TimeUnit.MILLISECONDS);

            Long exitCode = dockerClient.inspectExecCmd(execId).exec().getExitCodeLong();
            return new ExecResult(exitCode == null ? UNFINISHED_EXIT_CODE : exitCode.intValue(), output.toString());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted executing command in container " + containerId, ie);
        }
    }

    /**
     * Fetches a container's log output (stdout + stderr, interleaved in arrival order).
     * A missing container yields an empty string rather than an error, so callers can serve
     * a log request racing a container removal without a 500.
     *
     * @param containerId the container to read logs from
     * @param tail        maximum number of trailing lines, or null for the full log
     * @param timestamps  when true, each line is prefixed with its RFC3339Nano timestamp
     * @return the collected log output, empty when the container has none or does not exist
     */
    public String logs(String containerId, Integer tail, boolean timestamps) {
        StringBuilder output = new StringBuilder();
        try {
            LogContainerCmd logCmd = dockerClient.logContainerCmd(containerId)
                    .withStdOut(true)
                    .withStdErr(true)
                    .withTimestamps(timestamps);
            if (tail != null && tail >= 0) {
                logCmd.withTail(tail);
            } else {
                logCmd.withTailAll();
            }
            logCmd.exec(new ResultCallback.Adapter<Frame>() {
                        @Override
                        public void onNext(Frame frame) {
                            output.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
                        }
                    })
                    .awaitCompletion(30, TimeUnit.SECONDS);
        } catch (NotFoundException e) {
            LOG.debugv("Container {0} not found; returning empty logs", containerId);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            LOG.warnv("Interrupted reading logs from container {0}", containerId);
        } catch (Exception e) {
            LOG.warnv("Error reading logs from container {0}: {1}", containerId, e.getMessage());
        }
        return output.toString();
    }

    /**
     * Copies a UTF-8 text file into a container before it is started.
     * Works correctly whether floci-az runs on the Docker host or inside a container,
     * because it uses the Docker API's archive injection instead of a bind mount.
     * The full directory tree is created if it does not yet exist.
     */
    public void copyFileToContainer(String containerId, String content, String targetPath) {
        copyBytesToContainer(containerId, content.getBytes(StandardCharsets.UTF_8), targetPath);
    }

    /** Copies arbitrary binary content into a container via the Docker archive API. */
    public void copyBytesToContainer(String containerId, byte[] bytes, String targetPath) {
        copyFilesToContainer(containerId, Map.of(targetPath, bytes));
    }

    /**
     * Copies several files into a created container in a single archive upload, keyed by absolute
     * target path. A caller injecting more than one file before start must use this rather than
     * one {@link #copyBytesToContainer} call per file.
     * <p>
     * Podman writes an archive into the container's own filesystem even beneath a volume mount
     * point, and fills an empty volume from that directory once, on the second archive upload it
     * receives (or at start if there was only one). A file uploaded by that second call or later
     * is then hidden under the volume when the container starts. One upload defers the fill to
     * start, so every file reaches the volume. Docker writes uploads straight into the volume
     * either way.
     */
    public void copyFilesToContainer(String containerId, Map<String, byte[]> files) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (TarArchiveOutputStream tar = new TarArchiveOutputStream(baos)) {
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU);
                for (Map.Entry<String, byte[]> file : files.entrySet()) {
                    String targetPath = file.getKey();
                    String entryName = targetPath.startsWith("/") ? targetPath.substring(1) : targetPath;
                    TarArchiveEntry entry = new TarArchiveEntry(entryName);
                    entry.setSize(file.getValue().length);
                    tar.putArchiveEntry(entry);
                    tar.write(file.getValue());
                    tar.closeArchiveEntry();
                }
            }
            dockerClient.copyArchiveToContainerCmd(containerId)
                    .withRemotePath("/")
                    .withTarInputStream(new ByteArrayInputStream(baos.toByteArray()))
                    .exec();
            LOG.debugv("Copied {0} into container {1}", files.keySet(), containerId);
        } catch (IOException e) {
            throw new RuntimeException("Failed to copy files to container: " + files.keySet(), e);
        }
    }

    /**
     * Copies a tar archive into a created container, extracted at its filesystem root, read from {@code tar} as it is
     * uploaded rather than held in memory: for content too large for {@link #copyFilesToContainer}, such as a site's
     * deployed package. The caller closes {@code tar}.
     */
    public void copyArchiveToContainer(String containerId, InputStream tar) {
        dockerClient.copyArchiveToContainerCmd(containerId)
                .withRemotePath("/")
                .withTarInputStream(tar)
                .exec();
        LOG.debugv("Copied an archive into container {0}", containerId);
    }

    /**
     * Returns {@code true} if the container runtime (Docker, Moby, or Podman) has a volume
     * with the given name. The volume does not need to be attached to the current container.
     * <p>
     * This method uses the Docker Engine API ({@code /volumes/{name}}) which is supported
     * by Docker, Moby, and Podman runtimes on all operating systems.
     *
     * @param name the volume name to look up
     * @return {@code true} if the volume exists, {@code false} otherwise
     */
    public boolean volumeExists(String name) {
        if (name == null || name.isBlank()) return false;
        // Is a Unix absolute or relative path (e.g. "/var/lib/data", "./data", "../data")
        if (name.startsWith("/") || name.startsWith(".")) return false;
        // Is a Windows absolute path (e.g. "C:\Users\data", "D:/sources/data")
        if (name.length() >= 3 && Character.isLetter(name.charAt(0))
                && name.charAt(1) == ':' && (name.charAt(2) == '\\' || name.charAt(2) == '/'))
            return false;
        try {
            dockerClient.inspectVolumeCmd(name).exec();
            return true;
        } catch (NotFoundException e) {
            return false;
        } catch (DockerException e) {
            LOG.warnv("Failed to inspect volume ''{0}'': {1}", name, e.getMessage());
            return false;
        }
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    private HostConfig buildHostConfig(ContainerSpec spec) {
        HostConfig hostConfig = HostConfig.newHostConfig();

        if (spec.privileged()) hostConfig.withPrivileged(true);
        if (spec.init()) hostConfig.withInit(true);

        if (spec.cgroupnsMode() != null && !spec.cgroupnsMode().isBlank()) {
            hostConfig.withCgroupnsMode(spec.cgroupnsMode());
        }

        // Supplementary groups (Docker --group-add), e.g. to give a process access to a
        // group-shared volume without changing its primary uid/gid.
        if (spec.groupAdd() != null && !spec.groupAdd().isEmpty()) {
            hostConfig.withGroupAdd(spec.groupAdd());
        }

        if (spec.hasMemoryLimit()) hostConfig.withMemory(spec.memoryBytes());

        if (spec.hasPortBindings()) {
            Ports ports = new Ports();
            boolean publishLoopback = config.docker().publishLoopback();
            for (Map.Entry<Integer, Integer> entry : spec.portBindings().entrySet()) {
                int containerPort = entry.getKey();
                int hostPort = entry.getValue();
                // 0 leaves the choice to Docker, which assigns a free host port atomically when it
                // binds; the bound port is read back from the inspected container after start.
                // Probing for one here would look in floci-az's own network namespace, not the
                // Docker host's, and reserve nothing between the probe and the bind.
                boolean loopback = (publishLoopback || hostPort == 0 && spec.loopbackPorts().contains(containerPort))
                        && localDaemon();
                Ports.Binding binding = publishedBinding(loopback, hostPort);
                ports.bind(ExposedPort.tcp(containerPort), binding);
                LOG.debugv("Port binding: {0} -> {1}", String.valueOf(containerPort),
                        hostPort == 0 ? "any" : String.valueOf(hostPort));
            }
            hostConfig.withPortBindings(ports);
        }

        // Only set networkMode during creation when there are no host port bindings;
        // containers with port bindings connect to the named network via connectToNetworkCmd()
        // after start to avoid suppressing port publishing on Docker Desktop (macOS).
        if (joinsNetworkAtCreate(spec)) {
            hostConfig.withNetworkMode(spec.networkMode());
        }

        if (spec.mounts() != null && !spec.mounts().isEmpty()) hostConfig.withMounts(spec.mounts());
        if (spec.binds() != null && !spec.binds().isEmpty())
            hostConfig.withBinds(spec.binds().toArray(new Bind[0]));
        if (spec.extraHosts() != null && !spec.extraHosts().isEmpty())
            hostConfig.withExtraHosts(spec.extraHosts().toArray(new String[0]));
        if (spec.hasLogConfig()) hostConfig.withLogConfig(spec.logConfig());
        // DNS servers — used to inject floci-az's embedded DNS so spawned containers
        // can resolve emulated hostnames to floci-az's Docker network IP.
        if (spec.dnsServers() != null && !spec.dnsServers().isEmpty())
            hostConfig.withDns(spec.dnsServers().toArray(new String[0]));

        return hostConfig;
    }

    private ContainerInfo resolveContainerInfo(String containerId, ContainerSpec spec) {
        if (spec.exposedPorts() == null || spec.exposedPorts().isEmpty()) {
            return new ContainerInfo(containerId, Map.of());
        }
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        Map<Integer, EndpointInfo> endpoints = new HashMap<>();
        Map<Integer, Integer> publishedHostPorts = new HashMap<>();
        for (int containerPort : spec.exposedPorts()) {
            endpoints.put(containerPort, resolveEndpoint(inspect, containerPort, spec.networkMode()));
            readPublishedHostPort(inspect, containerPort)
                    .ifPresent(hostPort -> publishedHostPorts.put(containerPort, hostPort));
        }
        return new ContainerInfo(containerId, endpoints, publishedHostPorts);
    }

    private EndpointInfo resolveEndpoint(InspectContainerResponse inspect, int containerPort) {
        return resolveEndpoint(inspect, containerPort, null);
    }

    private EndpointInfo resolveEndpoint(InspectContainerResponse inspect, int containerPort,
                                         String preferredNetwork) {
        if (connectsAtPublishedPorts()) {
            OptionalInt hostPort = readPublishedHostPort(inspect, containerPort);
            if (hostPort.isPresent()) {
                return new EndpointInfo(daemonHost(), hostPort.getAsInt());
            }
            LOG.warnv("endpoint-mode is published, but container port {0} has no published "
                    + "binding; addressing it as in auto mode", String.valueOf(containerPort));
        }
        return resolveAutoEndpoint(inspect, containerPort, preferredNetwork);
    }

    /**
     * The endpoint {@code auto} mode gives, whatever the configured mode: for callers whose
     * address must pair with a container port rather than a published one (e.g. an ACI group's
     * reported IP, which clients combine with the group's container ports).
     */
    public EndpointInfo resolveAutoEndpoint(String containerId, int containerPort) {
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        return resolveAutoEndpoint(inspect, containerPort, null);
    }

    private EndpointInfo resolveAutoEndpoint(InspectContainerResponse inspect, int containerPort,
                                             String preferredNetwork) {
        if (!containerDetector.isRunningInContainer()) {
            // Native mode: use localhost and the bound host port
            Map<ExposedPort, Ports.Binding[]> bindings = inspect.getNetworkSettings().getPorts().getBindings();
            Ports.Binding[] binding = bindings.get(ExposedPort.tcp(containerPort));
            if (binding != null && binding.length > 0) {
                int hostPort = Integer.parseInt(binding[0].getHostPortSpec());
                return new EndpointInfo("localhost", hostPort);
            }
            // Fallback to container port
            return new EndpointInfo("localhost", containerPort);
        } else {
            // Container mode: use container IP on the docker network.
            // Prefer the configured network's IP — the container may be on multiple
            // networks (bridge + the configured network) when connectToNetworkCmd()
            // is used instead of withNetworkMode() during creation.
            String containerIp = resolveContainerIp(inspect, preferredNetwork);
            return new EndpointInfo(containerIp, containerPort);
        }
    }

    /**
     * True when containers on {@code network} reach each other by container name. Docker resolves
     * names only on user-defined networks: the default {@code bridge}, which a container created
     * without a network joins, does not.
     */
    public static boolean resolvesContainerNames(String network) {
        return network != null && !network.isBlank() && !BUILT_IN_NETWORKS.contains(network);
    }

    /**
     * Whether the container joins {@code networkMode} at creation. One that publishes host ports from a host-run
     * floci-az is created on the default bridge and connected after start, so port publishing survives on Docker
     * Desktop.
     */
    private boolean joinsNetworkAtCreate(ContainerSpec spec) {
        return spec.networkMode() != null && !spec.networkMode().isBlank()
                && (!spec.hasPortBindings() || containerDetector.isRunningInContainer());
    }

    /**
     * Whether the spec's aliases can be sent: the daemon refuses the create, or the connect, with
     * aliases on a built-in network ("network-scoped alias is supported only for containers in user
     * defined networks"), and such a network would not resolve them anyway.
     */
    static boolean takesNetworkAliases(ContainerSpec spec) {
        return spec.networkAliases() != null && !spec.networkAliases().isEmpty()
                && resolvesContainerNames(spec.networkMode());
    }

    /**
     * Where floci-az, running in a container in {@code auto} mode, connects to a sidecar's
     * container port: the container name on a user-defined network, where it stays valid across
     * a restart of the sidecar, and otherwise the container IP {@link #startCreated} resolved,
     * since the default bridge cannot resolve the name.
     */
    public static EndpointInfo containerNetworkEndpoint(ContainerSpec spec, ContainerInfo info,
                                                        int containerPort) {
        if (!resolvesContainerNames(spec.networkMode())) {
            EndpointInfo resolved = info.getEndpoint(containerPort);
            if (resolved != null && resolved.host() != null && !resolved.host().isBlank()) {
                return resolved;
            }
        }
        return new EndpointInfo(spec.name(), containerPort);
    }

    /**
     * True when sidecars are reported to clients at the Docker daemon's host and their published
     * ports ({@code floci-az.docker.endpoint-mode=published}). floci-az's own connections use them
     * too unless {@link #connectsAtPublishedPorts()} says otherwise.
     */
    public boolean publishedEndpoints() {
        return config.docker().endpointMode() == EmulatorConfig.DockerEndpointMode.PUBLISHED;
    }

    /**
     * The binding for a published port: on {@code 127.0.0.1} when {@code loopback}, otherwise on every
     * interface. A {@code 0} host port leaves the port number to Docker in both cases.
     */
    static Ports.Binding publishedBinding(boolean loopback, int hostPort) {
        if (loopback) {
            return hostPort == 0
                    ? Ports.Binding.bindIp(LOOPBACK)
                    : Ports.Binding.bindIpAndPort(LOOPBACK, hostPort);
        }
        return hostPort == 0 ? Ports.Binding.empty() : Ports.Binding.bindPort(hostPort);
    }

    /** Whether the Docker daemon runs on this machine, so a port it publishes on loopback is one floci-az reaches. */
    private boolean localDaemon() {
        return isLocalSocket(DockerClientProducer.resolveEffectiveDockerHost(
                config.docker().dockerHost(), System.getenv("DOCKER_HOST")));
    }

    /**
     * True when floci-az itself connects to sidecars at the daemon's host and published ports, which
     * {@link ContainerInfo#getEndpoint} then returns. That is published mode, except when floci-az
     * runs in a container and talks to a local Docker socket: the daemon host is then
     * {@code localhost}, which inside floci-az's container is floci-az itself, so floci-az reaches its
     * sidecars over the container network, as in auto mode, while clients are still given the
     * published ports. A {@code tcp://} daemon, kubedock's {@code tcp://localhost} in a shared pod
     * included, keeps the published address for both.
     */
    public boolean connectsAtPublishedPorts() {
        Boolean connects = connectsAtPublishedPorts;
        if (connects == null) {
            connects = publishedEndpoints() && !(containerDetector.isRunningInContainer()
                    && isLocalSocket(DockerClientProducer.resolveEffectiveDockerHost(
                            config.docker().dockerHost(), System.getenv("DOCKER_HOST"))));
            connectsAtPublishedPorts = connects;
        }
        return connects;
    }

    /**
     * Whether a Docker host names a socket on this machine ({@code unix://}, {@code npipe://}, or
     * nothing, which the client resolves to the default socket) rather than a daemon reached over
     * the network. The complement of the hosts {@link #daemonHostname} takes a hostname from.
     */
    static boolean isLocalSocket(String dockerHost) {
        if (dockerHost == null || dockerHost.isBlank()) {
            return true;
        }
        try {
            URI uri = URI.create(dockerHost);
            String scheme = uri.getScheme();
            return scheme == null || !(scheme.equalsIgnoreCase("tcp") || scheme.equalsIgnoreCase("http")
                    || scheme.equalsIgnoreCase("https")) || uri.getHost() == null || uri.getHost().isBlank();
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    /**
     * The host sidecars are reached at in published mode: the host of a {@code tcp://} Docker
     * daemon, or {@code localhost} for a local socket. Uses the same resolution as the Docker
     * client itself, so the two always agree.
     */
    public String daemonHost() {
        String host = daemonHost;
        if (host == null) {
            host = daemonHostname(DockerClientProducer.resolveEffectiveDockerHost(
                    config.docker().dockerHost(), System.getenv("DOCKER_HOST")));
            daemonHost = host;
        }
        return host;
    }

    /**
     * The Docker daemon's host as an address, for fields that hold one (an ACI group's
     * {@code ipAddress.ip}, the host a service reports to clients, a certificate SAN): the same as
     * {@link #daemonHost()} but with an IPv6 literal's URL brackets removed.
     */
    public String daemonAddress() {
        return HostLiterals.bare(daemonHost());
    }

    public static String daemonHostname(String dockerHost) {
        if (dockerHost != null && !dockerHost.isBlank()) {
            try {
                URI uri = URI.create(dockerHost);
                String scheme = uri.getScheme();
                String host = uri.getHost();
                if (scheme != null && host != null && !host.isBlank()
                        && (scheme.equalsIgnoreCase("tcp") || scheme.equalsIgnoreCase("http")
                            || scheme.equalsIgnoreCase("https"))) {
                    // An IPv6 literal keeps its brackets: callers build URLs from this host
                    // (AKS, ACR), and InetAddress accepts the bracketed form for sockets too.
                    return host;
                }
            } catch (IllegalArgumentException e) {
                LOG.debugv("Could not parse Docker host {0}: {1}", dockerHost, e.getMessage());
            }
        }
        return "localhost";
    }

    private String resolveContainerIp(InspectContainerResponse inspect, String preferredNetwork) {
        Map<String, ContainerNetwork> networks = inspect.getNetworkSettings().getNetworks();
        if (networks != null) {
            // Prefer the configured network so that when the container is on both
            // bridge (default) and the service network, we return the right IP.
            if (preferredNetwork != null && networks.containsKey(preferredNetwork)) {
                String ip = networks.get(preferredNetwork).getIpAddress();
                if (ip != null && !ip.isBlank()) return ip;
            }
            // Fall back to any network
            for (Map.Entry<String, ContainerNetwork> entry : networks.entrySet()) {
                String ip = entry.getValue().getIpAddress();
                if (ip != null && !ip.isBlank()) return ip;
            }
        }
        // Fallback to the global IP
        return inspect.getNetworkSettings().getIpAddress();
    }

    /**
     * Information about a created or adopted container.
     *
     * @param containerId the Docker container ID
     * @param endpoints map of container port to resolved endpoint (host:port for connection)
     * @param publishedHostPorts map of container port to the host port it is published on;
     *                           a port without a binding is absent
     */
    public record ContainerInfo(
            String containerId,
            Map<Integer, EndpointInfo> endpoints,
            Map<Integer, Integer> publishedHostPorts
    ) {
        public ContainerInfo(String containerId, Map<Integer, EndpointInfo> endpoints) {
            this(containerId, endpoints, Map.of());
        }

        /**
         * Gets the endpoint for a specific container port.
         */
        public EndpointInfo getEndpoint(int containerPort) {
            return endpoints.get(containerPort);
        }

        /**
         * Gets the host port a container port is published on, regardless of whether
         * floci-az itself runs inside a container. Empty when the port has no binding.
         */
        public OptionalInt publishedHostPort(int containerPort) {
            Integer published = publishedHostPorts.get(containerPort);
            return published != null ? OptionalInt.of(published) : OptionalInt.empty();
        }
    }

    /**
     * Network endpoint information for connecting to a container.
     *
     * @param host the host to connect to (localhost in native mode, container IP in Docker mode)
     * @param port the port to connect to
     */
    public record EndpointInfo(String host, int port) {
        @Override
        public String toString() {
            return host + ":" + port;
        }
    }
}
