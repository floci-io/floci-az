package io.floci.az.core.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.NetworkSettings;
import com.github.dockerjava.api.model.Ports;
import io.floci.az.config.EmulatorConfig;
import io.floci.az.config.EmulatorConfig.DockerEndpointMode;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.net.InetAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/**
 * How floci-az addresses a sidecar. {@code auto} must behave exactly as before; {@code published}
 * uses the Docker daemon's host and the published port, which is what a remote daemon
 * (docker-in-docker, kubedock) needs: its container IPs aren't reachable from floci-az.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ContainerLifecycleManager: sidecar endpoint mode")
class ContainerLifecycleManagerEndpointModeTest {

    private static final String CONTAINER_ID = "c1";
    private static final String CONTAINER_IP = "172.18.0.5";
    private static final int CONTAINER_PORT = 5672;
    private static final int HOST_PORT = 5673;

    @Mock
    DockerClient dockerClient;

    @Mock
    ImageCacheService imageCacheService;

    @Mock
    ContainerDetector containerDetector;

    @Mock
    EmulatorConfig config;

    @Mock
    EmulatorConfig.DockerConfig dockerConfig;

    @Mock
    InspectContainerCmd inspectCmd;

    @Mock
    InspectContainerResponse inspect;

    @Mock
    NetworkSettings networkSettings;

    @BeforeEach
    void setUp() {
        lenient().when(config.docker()).thenReturn(dockerConfig);
        lenient().when(dockerClient.inspectContainerCmd(CONTAINER_ID)).thenReturn(inspectCmd);
        lenient().when(inspectCmd.exec()).thenReturn(inspect);
        lenient().when(inspect.getNetworkSettings()).thenReturn(networkSettings);
        ContainerNetwork network = mock(ContainerNetwork.class);
        lenient().when(network.getIpAddress()).thenReturn(CONTAINER_IP);
        lenient().when(networkSettings.getNetworks()).thenReturn(Map.of("bridge", network));
        publishPort(true);
    }

    private void publishPort(boolean published) {
        Ports ports = new Ports();
        if (published) {
            ports.bind(ExposedPort.tcp(CONTAINER_PORT), Ports.Binding.bindPort(HOST_PORT));
        }
        lenient().when(networkSettings.getPorts()).thenReturn(ports);
    }

    private void mode(DockerEndpointMode mode, String dockerHost) {
        lenient().when(dockerConfig.endpointMode()).thenReturn(mode);
        lenient().when(dockerConfig.dockerHost()).thenReturn(dockerHost);
    }

    private ContainerLifecycleManager manager() {
        return new ContainerLifecycleManager(
                dockerClient, imageCacheService, containerDetector, config);
    }

    private ContainerLifecycleManager.EndpointInfo resolve() {
        return manager().resolveEndpoint(CONTAINER_ID, CONTAINER_PORT);
    }

    // ------------------------------------------------------------------- auto (unchanged)

    @Test
    @DisplayName("auto, floci-az on the host: localhost and the published port")
    void autoOnHost() {
        mode(DockerEndpointMode.AUTO, "unix:///var/run/docker.sock");
        lenient().when(containerDetector.isRunningInContainer()).thenReturn(false);
        assertEquals(new ContainerLifecycleManager.EndpointInfo("localhost", HOST_PORT), resolve());
    }

    @Test
    @DisplayName("auto, floci-az in a container: the container IP and the internal port")
    void autoInContainer() {
        mode(DockerEndpointMode.AUTO, "unix:///var/run/docker.sock");
        lenient().when(containerDetector.isRunningInContainer()).thenReturn(true);
        assertEquals(new ContainerLifecycleManager.EndpointInfo(CONTAINER_IP, CONTAINER_PORT), resolve());
    }

    @Test
    @DisplayName("an unset endpoint mode behaves as auto")
    void unsetModeIsAuto() {
        mode(null, "unix:///var/run/docker.sock");
        lenient().when(containerDetector.isRunningInContainer()).thenReturn(true);
        assertFalse(manager().publishedEndpoints());
        assertEquals(new ContainerLifecycleManager.EndpointInfo(CONTAINER_IP, CONTAINER_PORT), resolve());
    }

    // ------------------------------------------------------------------------- published

    @Test
    @DisplayName("published, docker-in-docker: the daemon's host and the published port")
    void publishedUsesDaemonHost() {
        mode(DockerEndpointMode.PUBLISHED, "tcp://docker:2375");
        lenient().when(containerDetector.isRunningInContainer()).thenReturn(true);
        assertTrue(manager().publishedEndpoints());
        assertEquals(new ContainerLifecycleManager.EndpointInfo("docker", HOST_PORT), resolve());
    }

    /** kubedock in the same pod: it reports 127.0.0.1 as every container IP and serves published ports. */
    @Test
    @DisplayName("published, daemon on localhost (kubedock): localhost and the published port")
    void publishedWithLocalDaemon() {
        mode(DockerEndpointMode.PUBLISHED, "tcp://localhost:2475");
        lenient().when(containerDetector.isRunningInContainer()).thenReturn(true);
        assertEquals(new ContainerLifecycleManager.EndpointInfo("localhost", HOST_PORT), resolve());
    }

    @Test
    @DisplayName("published applies when floci-az runs on the host too")
    void publishedOnHost() {
        mode(DockerEndpointMode.PUBLISHED, "tcp://build-host.internal:2376");
        lenient().when(containerDetector.isRunningInContainer()).thenReturn(false);
        assertEquals(new ContainerLifecycleManager.EndpointInfo("build-host.internal", HOST_PORT), resolve());
    }

    @Test
    @DisplayName("published, port without a binding: falls back to the auto address")
    void publishedWithoutBindingFallsBack() {
        mode(DockerEndpointMode.PUBLISHED, "tcp://docker:2375");
        publishPort(false);
        lenient().when(containerDetector.isRunningInContainer()).thenReturn(true);
        assertEquals(new ContainerLifecycleManager.EndpointInfo(CONTAINER_IP, CONTAINER_PORT), resolve());
    }

    // A socket path other than the default, so a DOCKER_HOST set where the tests run cannot replace it.

    /** The Testcontainers shape: floci-az in a container, the host's socket mounted, published mode. */
    @ParameterizedTest(name = "{0}")
    @CsvSource({"unix:///run/podman/podman.sock", "npipe:////./pipe/podman_engine"})
    @DisplayName("published, in a container with a local socket: floci-az connects over the container network")
    void publishedInContainerWithLocalSocketConnectsOverTheContainerNetwork(String dockerHost) {
        mode(DockerEndpointMode.PUBLISHED, dockerHost);
        lenient().when(containerDetector.isRunningInContainer()).thenReturn(true);
        ContainerLifecycleManager manager = manager();

        assertTrue(manager.publishedEndpoints(), "clients are still given the published ports");
        assertFalse(manager.connectsAtPublishedPorts());
        assertEquals("localhost", manager.daemonHost());
        assertEquals(new ContainerLifecycleManager.EndpointInfo(CONTAINER_IP, CONTAINER_PORT),
                manager.resolveEndpoint(CONTAINER_ID, CONTAINER_PORT));
    }

    @Test
    @DisplayName("published, on the host with a local socket: localhost and the published port")
    void publishedOnHostWithLocalSocket() {
        mode(DockerEndpointMode.PUBLISHED, "unix:///run/podman/podman.sock");
        lenient().when(containerDetector.isRunningInContainer()).thenReturn(false);
        assertTrue(manager().connectsAtPublishedPorts());
        assertEquals(new ContainerLifecycleManager.EndpointInfo("localhost", HOST_PORT), resolve());
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(value = {
        "unix:///var/run/docker.sock, true",
        "npipe:////./pipe/docker_engine, true",
        "'', true",
        "tcp://docker:2375, false",
        "tcp://localhost:2475, false",
        "http://127.0.0.1:2375, false",
        "https://build-host.internal:2376, false"
    })
    @DisplayName("a Docker host is a local socket unless it names a host over tcp, http or https")
    void localSocketDetection(String dockerHost, boolean localSocket) {
        assertEquals(localSocket, ContainerLifecycleManager.isLocalSocket(dockerHost));
    }

    // ------------------------------------------------------------------- daemon hostname

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource({
            "tcp://docker:2375, docker",
            "tcp://localhost:2475, localhost",
            "tcp://10.0.0.7:2376, 10.0.0.7",
            "TCP://Build-Host:2376, Build-Host",
            "http://docker:2375, docker",
            "https://docker:2376, docker",
            "'tcp://[::1]:2375', [::1]",
            "unix:///var/run/docker.sock, localhost",
            "npipe:////./pipe/docker_engine, localhost",
            "'', localhost",
            "not a uri, localhost"
    })
    @DisplayName("the daemon hostname comes from the Docker host URI")
    void daemonHostname(String dockerHost, String expected) {
        assertEquals(expected, ContainerLifecycleManager.daemonHostname(dockerHost));
    }

    /** Keeping the brackets makes the host usable in URLs (AKS, ACR) and still valid for sockets. */
    @Test
    @DisplayName("published, IPv6 daemon: the bracketed host, usable in URLs and sockets")
    void publishedIpv6Daemon() throws Exception {
        mode(DockerEndpointMode.PUBLISHED, "tcp://[::1]:2375");
        lenient().when(containerDetector.isRunningInContainer()).thenReturn(true);
        ContainerLifecycleManager.EndpointInfo ep = resolve();
        assertEquals(new ContainerLifecycleManager.EndpointInfo("[::1]", HOST_PORT), ep);
        assertEquals("https://[::1]:" + HOST_PORT, URI.create("https://" + ep.host() + ":" + ep.port()).toString());
        assertTrue(InetAddress.getByName(ep.host()).isLoopbackAddress());
    }

    @Test
    @DisplayName("daemonAddress is daemonHost without an IPv6 literal's URL brackets")
    void daemonAddressIsBare() {
        mode(DockerEndpointMode.PUBLISHED, "tcp://[::1]:2375");
        assertEquals("[::1]", manager().daemonHost());
        assertEquals("::1", manager().daemonAddress());
        mode(DockerEndpointMode.PUBLISHED, "tcp://docker:2375");
        assertEquals("docker", manager().daemonAddress());
    }

    @Test
    @DisplayName("resolveAutoEndpoint ignores published mode")
    void autoEndpointIgnoresPublishedMode() {
        mode(DockerEndpointMode.PUBLISHED, "tcp://docker:2375");
        lenient().when(containerDetector.isRunningInContainer()).thenReturn(true);
        assertEquals(new ContainerLifecycleManager.EndpointInfo(CONTAINER_IP, CONTAINER_PORT),
                manager().resolveAutoEndpoint(CONTAINER_ID, CONTAINER_PORT));
    }

    // ------------------------------------------------------- container-network addressing

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource({
            "app-net, true",
            "floci-az_default, true",
            "bridge, false",
            "default, false",
            "host, false",
            "none, false",
            "'', false"
    })
    @DisplayName("only user-defined networks resolve container names")
    void resolvesContainerNames(String network, boolean expected) {
        assertEquals(expected, ContainerLifecycleManager.resolvesContainerNames(network));
    }

    @Test
    @DisplayName("a container created without a network is on the default bridge: no name resolution")
    void noNetworkDoesNotResolveNames() {
        assertFalse(ContainerLifecycleManager.resolvesContainerNames(null));
    }

    @Test
    @DisplayName("container mode on a user-defined network: the sidecar is addressed by name")
    void containerNetworkEndpointOnUserDefinedNetwork() {
        assertEquals(new ContainerLifecycleManager.EndpointInfo("floci-az-redis-1", 6379),
                ContainerLifecycleManager.containerNetworkEndpoint(
                        spec("floci-az-redis-1", "app-net"), startedAt(CONTAINER_IP, 6379), 6379));
    }

    @Test
    @DisplayName("container mode on the default bridge: the sidecar is addressed by container IP")
    void containerNetworkEndpointOnDefaultBridge() {
        ContainerLifecycleManager.ContainerInfo info = startedAt(CONTAINER_IP, 6379);
        assertEquals(new ContainerLifecycleManager.EndpointInfo(CONTAINER_IP, 6379),
                ContainerLifecycleManager.containerNetworkEndpoint(spec("floci-az-redis-1", "bridge"), info, 6379));
        assertEquals(new ContainerLifecycleManager.EndpointInfo(CONTAINER_IP, 6379),
                ContainerLifecycleManager.containerNetworkEndpoint(spec("floci-az-redis-1", null), info, 6379));
    }

    @Test
    @DisplayName("default bridge without a resolved IP: falls back to the name")
    void containerNetworkEndpointWithoutIpFallsBackToName() {
        assertEquals(new ContainerLifecycleManager.EndpointInfo("floci-az-redis-1", 6379),
                ContainerLifecycleManager.containerNetworkEndpoint(spec("floci-az-redis-1", "bridge"),
                        new ContainerLifecycleManager.ContainerInfo("c1", Map.of()), 6379));
    }

    private static ContainerSpec spec(String name, String network) {
        return new ContainerSpec("image:test", name, List.of(), null, null, null, Map.of(), List.of(), network,
                List.of(), List.of(), List.of(), Map.of(), null, false, null, List.of(), null, null, List.of());
    }

    private static ContainerLifecycleManager.ContainerInfo startedAt(String host, int port) {
        return new ContainerLifecycleManager.ContainerInfo("c1",
                Map.of(port, new ContainerLifecycleManager.EndpointInfo(host, port)));
    }

    @Test
    @DisplayName("a missing Docker host resolves to localhost")
    void daemonHostnameNull() {
        assertEquals("localhost", ContainerLifecycleManager.daemonHostname(null));
    }
}
