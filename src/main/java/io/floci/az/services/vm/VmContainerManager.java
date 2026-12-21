package io.floci.az.services.vm;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.docker.ContainerBuilder;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.core.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.az.core.docker.ContainerLifecycleManager.ContainerPresence;
import io.floci.az.core.docker.ContainerLifecycleManager.ContainerStateInfo;
import io.floci.az.core.docker.ContainerSpec;
import io.floci.az.core.docker.ContainerStorageHelper;
import io.floci.az.services.vm.VmModels.VirtualMachine;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Manages the Docker lifecycle of containers backing virtual machines in non-mocked mode
 * ({@code floci-az.services.vm.mocked=false}).
 *
 * <p>Each VM is backed by one long-lived Linux container kept alive with
 * {@code tail -f /dev/null} (mirroring the AWS sibling's EC2 backing). Azure power actions map
 * onto Docker operations:</p>
 * <ul>
 *   <li>{@code start} → docker start</li>
 *   <li>{@code powerOff} / {@code deallocate} → docker stop (container retained)</li>
 *   <li>{@code restart} / {@code redeploy} / {@code reapply} → docker restart</li>
 *   <li>delete → docker stop + remove</li>
 * </ul>
 *
 * <p>Per the floci-az sidecar rules this never calls {@code dockerClient} directly — it goes
 * through {@link ContainerBuilder} and {@link ContainerLifecycleManager} — and all Docker
 * failures are non-fatal so the service degrades gracefully when Docker is unavailable.</p>
 */
@ApplicationScoped
public class VmContainerManager {

    private static final Logger LOG = Logger.getLogger(VmContainerManager.class);

    /** Keep-alive command so a stock base image stays running as an emulated VM. */
    private static final List<String> KEEP_ALIVE = List.of("tail", "-f", "/dev/null");
    private static final int STOP_TIMEOUT_SECONDS = 10;

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final VmImageResolver imageResolver;
    private final EmulatorConfig config;

    @Inject
    public VmContainerManager(ContainerBuilder containerBuilder,
                              ContainerLifecycleManager lifecycleManager,
                              VmImageResolver imageResolver,
                              EmulatorConfig config) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.imageResolver = imageResolver;
        this.config = config;
    }

    /**
     * Launches a keep-alive container backing the VM and records its id on {@code vm}.
     * The VM stays in {@code provisioningState=Creating} until the readiness poller observes the
     * container running.
     */
    public void startVm(VirtualMachine vm) {
        String image = resolveImage(vm);
        String containerName = containerName(vm);

        LOG.infov("Starting container for VM {0} using image {1}", vm.getName(), image);

        lifecycleManager.removeIfExists(containerName);

        ContainerSpec spec = containerBuilder.newContainer(image)
                .withName(containerName)
                .withLabels(ContainerStorageHelper.resourceIdentityLabels("vm", vm.getName(),
                        vm.getSubscriptionId(), vm.getResourceGroup(), vm.getLocation()))
                .withCmd(KEEP_ALIVE)
                // tail as PID 1 ignores SIGTERM, so every power-off and restart sat out the whole
                // stop timeout before Docker killed it; under init it exits on the signal.
                .withInit(true)
                .withDockerNetwork(config.docker().network())
                .withLogRotation()
                .build();

        ContainerInfo info = lifecycleManager.createAndStart(spec);
        vm.setContainerId(info.containerId());

        LOG.infov("Container {0} started for VM {1}", info.containerId(), vm.getName());
    }

    /** True once the backing container is up — the readiness signal for a plain VM. */
    public boolean isRunning(VirtualMachine vm) {
        return vm.getContainerId() != null
                && lifecycleManager.isContainerRunning(vm.getContainerId());
    }

    /** Addresses of the network namespaces backing this VM, for guest-scoped metadata requests. */
    public List<String> addresses(VirtualMachine vm) {
        return vm.getContainerId() == null ? List.of() : lifecycleManager.containerAddresses(vm.getContainerId());
    }

    /*
     * The power actions report whether Docker reached the target state. ContainerLifecycleManager logs and
     * swallows a Docker error, so the outcome is read back from Docker afterwards, as AciContainerGroupManager
     * does for container groups. Without that a failed action would look like a success to the VM's operation.
     */

    /** Power-on: start the (stopped) backing container. True once Docker reports it running. */
    public boolean startContainer(VirtualMachine vm) {
        if (vm.getContainerId() == null) {
            return false;
        }
        lifecycleManager.start(vm.getContainerId());
        return lifecycleManager.isContainerRunning(vm.getContainerId());
    }

    /**
     * Power-off / deallocate: stop the backing container but keep it for a later start. True once Docker
     * confirms it is not running; an inspect that fails proves nothing, so it counts as not stopped.
     */
    public boolean stopContainer(VirtualMachine vm) {
        if (vm.getContainerId() == null) {
            return true;
        }
        lifecycleManager.stop(vm.getContainerId(), STOP_TIMEOUT_SECONDS);
        ContainerPresence presence = lifecycleManager.presence(vm.getContainerId());
        return presence == ContainerPresence.STOPPED || presence == ContainerPresence.ABSENT;
    }

    /**
     * Restart: bounce the backing container in place. True when Docker reports it running with a start time
     * other than the one it had before, since a container whose restart failed may still be running from before.
     */
    public boolean restartContainer(VirtualMachine vm) {
        if (vm.getContainerId() == null) {
            return false;
        }
        String startedBefore = lifecycleManager.containerState(vm.getContainerId())
                .map(ContainerStateInfo::startedAt)
                .orElse(null);
        lifecycleManager.restart(vm.getContainerId(), STOP_TIMEOUT_SECONDS);
        return lifecycleManager.containerState(vm.getContainerId())
                .filter(ContainerStateInfo::isRunning)
                .filter(state -> startedBefore != null && !Objects.equals(startedBefore, state.startedAt()))
                .isPresent();
    }

    /** Delete: stop and remove the backing container. */
    public void removeVm(VirtualMachine vm) {
        if (vm.getContainerId() != null) {
            lifecycleManager.stopAndRemove(vm.getContainerId(), null);
        } else {
            lifecycleManager.removeIfExists(containerName(vm));
        }
    }

    private String resolveImage(VirtualMachine vm) {
        Map<String, Object> imageReference = imageReference(vm);
        if (imageReference != null) {
            return imageResolver.resolve(imageReference);
        }
        return config.services().vm().defaultImage();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> imageReference(VirtualMachine vm) {
        if (vm.getProperties() == null) {
            return null;
        }
        Object storageProfile = vm.getProperties().get("storageProfile");
        if (storageProfile instanceof Map<?, ?> sp) {
            Object imageRef = ((Map<String, Object>) sp).get("imageReference");
            if (imageRef instanceof Map<?, ?> ir) {
                return (Map<String, Object>) ir;
            }
        }
        return null;
    }

    String containerName(VirtualMachine vm) {
        String id = vm.getVmId() != null
                ? vm.getVmId().replace("-", "")
                : sanitize(vm.getName());
        if (id.length() > 12) {
            id = id.substring(0, 12);
        }
        return ContainerStorageHelper.dockerName(config, "vm-" + id);
    }

    private static String sanitize(String name) {
        return name == null ? "unknown" : name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }
}
