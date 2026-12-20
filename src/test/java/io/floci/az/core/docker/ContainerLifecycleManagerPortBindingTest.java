package io.floci.az.core.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.StartContainerCmd;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.NetworkSettings;
import com.github.dockerjava.api.model.Ports;
import io.floci.az.config.EmulatorConfig;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A {@code 0} host port in a spec means "any port". It must reach Docker as an empty binding so the
 * daemon assigns a free host port when it binds, rather than floci-az probing for one in its own
 * network namespace, which says nothing about the Docker host and reserves nothing before the bind.
 */
@ExtendWith(MockitoExtension.class)
class ContainerLifecycleManagerPortBindingTest {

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

    @BeforeEach
    void setUp() {
        lenient().when(config.docker()).thenReturn(dockerConfig);
        lenient().when(dockerConfig.resourceNamespace()).thenReturn(Optional.empty());
    }

    @Test
    void aZeroHostPortLeavesTheChoiceToDocker() {
        Ports.Binding binding = bindingFor(Map.of(8080, 0), 8080);

        assertTrue(binding.getHostPortSpec() == null || binding.getHostPortSpec().isEmpty(),
                "a dynamic port must be sent without a host port, got " + binding.getHostPortSpec());
    }

    @Test
    void aFixedHostPortIsSentAsIs() {
        Ports.Binding binding = bindingFor(Map.of(6379, 6380), 6379);

        assertEquals("6380", binding.getHostPortSpec());
    }

    @Test
    void withoutPublishLoopbackPortsArePublishedOnEveryInterface() {
        Ports.Binding fixed = bindingFor(Map.of(6379, 6380), 6379);

        assertNull(fixed.getHostIp(), "publish-loopback off must leave the host IP to Docker");
    }

    @Test
    void publishLoopbackBindsAFixedPortToLoopback() {
        when(dockerConfig.publishLoopback()).thenReturn(true);

        Ports.Binding binding = bindingFor(Map.of(5672, 5673), 5672);

        assertEquals("127.0.0.1", binding.getHostIp());
        assertEquals("5673", binding.getHostPortSpec());
    }

    @Test
    void publishLoopbackBindsADynamicPortToLoopbackAndLeavesThePortToDocker() {
        when(dockerConfig.publishLoopback()).thenReturn(true);

        Ports.Binding binding = bindingFor(Map.of(1433, 0), 1433);

        assertEquals("127.0.0.1", binding.getHostIp());
        assertTrue(binding.getHostPortSpec() == null || binding.getHostPortSpec().isEmpty(),
                "a dynamic port must be sent without a host port, got " + binding.getHostPortSpec());
    }

    @Test
    void publishLoopbackLeavesARemoteDaemonsPortsOnEveryInterface() {
        when(dockerConfig.publishLoopback()).thenReturn(true);
        when(dockerConfig.dockerHost()).thenReturn("tcp://docker:2375");

        Ports.Binding binding = bindingFor(Map.of(5672, 5673), 5672);

        assertNull(binding.getHostIp(), "a remote daemon's loopback is unreachable from floci-az");
        assertEquals("5673", binding.getHostPortSpec());
    }

    @Test
    void publishedBindingCoversEveryCase() {
        assertEquals(Ports.Binding.bindIpAndPort("127.0.0.1", 5673),
                ContainerLifecycleManager.publishedBinding(true, 5673));
        assertEquals(Ports.Binding.bindIp("127.0.0.1"),
                ContainerLifecycleManager.publishedBinding(true, 0));
        assertEquals(Ports.Binding.bindPort(5673),
                ContainerLifecycleManager.publishedBinding(false, 5673));
        assertEquals(Ports.Binding.empty(),
                ContainerLifecycleManager.publishedBinding(false, 0));
    }

    @Test
    void theCallerGetsThePortDockerAssignedToADynamicBinding() {
        lenient().when(dockerConfig.endpointMode()).thenReturn(EmulatorConfig.DockerEndpointMode.AUTO);
        stubCreate();
        StartContainerCmd startCmd = mock(StartContainerCmd.class);
        when(dockerClient.startContainerCmd("container-id")).thenReturn(startCmd);
        stubInspectWithPublishedPort(8080, 49153);

        ContainerLifecycleManager.ContainerInfo info =
                new ContainerLifecycleManager(dockerClient, imageCacheService, containerDetector, config)
                        .createAndStart(spec(Map.of(8080, 0)));

        // The spec asked for port 0. The caller must be handed what Docker bound, not 0 and not
        // the container port, or it connects to nothing.
        assertEquals(new ContainerLifecycleManager.EndpointInfo("localhost", 49153), info.getEndpoint(8080));
    }

    @Test
    void publishedModeReportsTheAssignedPortAtTheDaemonHost() {
        lenient().when(dockerConfig.endpointMode()).thenReturn(EmulatorConfig.DockerEndpointMode.PUBLISHED);
        stubCreate();
        StartContainerCmd startCmd = mock(StartContainerCmd.class);
        when(dockerClient.startContainerCmd("container-id")).thenReturn(startCmd);
        stubInspectWithPublishedPort(8080, 49153);
        ContainerLifecycleManager manager =
                new ContainerLifecycleManager(dockerClient, imageCacheService, containerDetector, config);

        ContainerLifecycleManager.ContainerInfo info = manager.createAndStart(spec(Map.of(8080, 0)));

        assertEquals(49153, info.getEndpoint(8080).port());
        assertEquals(manager.daemonHost(), info.getEndpoint(8080).host());
    }

    @Test
    void inAContainerTheCallerStillGetsThePublishedHostPort() {
        lenient().when(dockerConfig.endpointMode()).thenReturn(EmulatorConfig.DockerEndpointMode.AUTO);
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        stubCreate();
        StartContainerCmd startCmd = mock(StartContainerCmd.class);
        when(dockerClient.startContainerCmd("container-id")).thenReturn(startCmd);
        NetworkSettings networkSettings = stubInspectWithPublishedPort(8080, 49153);
        when(networkSettings.getIpAddress()).thenReturn("172.17.0.5");

        ContainerLifecycleManager.ContainerInfo info =
                new ContainerLifecycleManager(dockerClient, imageCacheService, containerDetector, config)
                        .createAndStart(spec(Map.of(8080, 0)));

        // floci-az connects from inside the Docker network, at the container IP and port; a client
        // on the host needs the port Docker published, which the endpoint no longer carries.
        assertEquals(new ContainerLifecycleManager.EndpointInfo("172.17.0.5", 8080), info.getEndpoint(8080));
        assertEquals(OptionalInt.of(49153), info.publishedHostPort(8080));
    }

    private void stubCreate() {
        CreateContainerCmd createCmd = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(dockerClient.createContainerCmd("busybox:stable")).thenReturn(createCmd);
        CreateContainerResponse response = mock(CreateContainerResponse.class);
        when(response.getId()).thenReturn("container-id");
        when(createCmd.exec()).thenReturn(response);
    }

    private NetworkSettings stubInspectWithPublishedPort(int containerPort, int hostPort) {
        Ports ports = new Ports();
        ports.bind(ExposedPort.tcp(containerPort), Ports.Binding.bindPort(hostPort));
        NetworkSettings networkSettings = mock(NetworkSettings.class);
        when(networkSettings.getPorts()).thenReturn(ports);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class);
        when(inspect.getNetworkSettings()).thenReturn(networkSettings);
        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        when(inspectCmd.exec()).thenReturn(inspect);
        when(dockerClient.inspectContainerCmd("container-id")).thenReturn(inspectCmd);
        return networkSettings;
    }

    private static ContainerSpec spec(Map<Integer, Integer> portBindings) {
        return new ContainerSpec(
                "busybox:stable", null, List.of(), null, null, null, portBindings,
                List.copyOf(portBindings.keySet()), null, List.of(), List.of(), List.of(), Map.of(), null,
                false, null, List.of(), null, null, List.of());
    }

    private Ports.Binding bindingFor(Map<Integer, Integer> portBindings, int containerPort) {
        CreateContainerCmd createCmd = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(dockerClient.createContainerCmd("busybox:stable")).thenReturn(createCmd);
        CreateContainerResponse response = mock(CreateContainerResponse.class);
        when(response.getId()).thenReturn("container-id");
        when(createCmd.exec()).thenReturn(response);

        new ContainerLifecycleManager(dockerClient, imageCacheService, containerDetector, config)
                .create(spec(portBindings));

        ArgumentCaptor<HostConfig> hostConfig = ArgumentCaptor.forClass(HostConfig.class);
        verify(createCmd).withHostConfig(hostConfig.capture());
        Ports.Binding[] bindings = hostConfig.getValue().getPortBindings().getBindings()
                .get(ExposedPort.tcp(containerPort));
        assertEquals(1, bindings.length);
        return bindings[0];
    }
}
