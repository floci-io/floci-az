package io.floci.az.services.web;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.docker.ContainerBuilder;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.core.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.az.core.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.az.services.web.WebSiteRuntimeManager.Launch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The runtime reads the site again under the site's lock, so a request that waited acts on the site as it is now. */
class WebSiteRuntimeManagerTest {

    private static final ArmResourceId ID = ArmResourceId.parse(
        "/subscriptions/sub/resourceGroups/rg/providers/Microsoft.Web/sites/shop").orElseThrow();
    private static final HostedSite SITE =
        new HostedSite(ID, "shop", "eastus", true, false, "DOCKER|nginx", null, Map.of(), Map.of());
    private static final Launch LAUNCH =
        new Launch(SITE, new WebSiteContainer("nginx", 80, List.of(), List.of()));

    private ServerSocket listening;
    private ContainerLifecycleManager lifecycleManager;
    private WebSiteRuntimeManager runtime;

    @BeforeEach
    void setUp() throws Exception {
        listening = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().dockerNetwork()).thenReturn(Optional.empty());
        when(config.services().appService().startTimeoutSeconds()).thenReturn(5);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        when(containerBuilder.newContainer(any())).thenReturn(mock(ContainerBuilder.Builder.class, RETURNS_SELF));
        lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("container-1",
            Map.of(80, new EndpointInfo("127.0.0.1", listening.getLocalPort()))));
        runtime = new WebSiteRuntimeManager(containerBuilder, lifecycleManager, config);
    }

    @AfterEach
    void tearDown() throws Exception {
        listening.close();
    }

    @Test
    void aRunningSiteKeepsItsContainer() {
        Optional<EndpointInfo> first = runtime.endpoint(ID, () -> Optional.of(LAUNCH));
        Optional<EndpointInfo> second = runtime.endpoint(ID, () -> Optional.of(LAUNCH));

        assertEquals(first, second);
        verify(lifecycleManager, times(1)).createAndStart(any());
    }

    @Test
    void aSiteGoneByTheTimeTheLockIsHeldStartsNothingAndStopsWhatRan() {
        runtime.endpoint(ID, () -> Optional.of(LAUNCH));

        Optional<EndpointInfo> endpoint = runtime.endpoint(ID, Optional::empty);

        assertEquals(Optional.empty(), endpoint);
        verify(lifecycleManager, times(1)).createAndStart(any());
        verify(lifecycleManager).stopAndRemove(eq("container-1"), isNull());
    }

    @Test
    void aSiteGoneBeforeItEverRanStartsNothing() {
        assertEquals(Optional.empty(), runtime.endpoint(ID, Optional::empty));

        verify(lifecycleManager, never()).createAndStart(any());
    }

    @Test
    void stopAllStopsEveryRunningSite() {
        runtime.endpoint(ID, () -> Optional.of(LAUNCH));

        runtime.stopAll();
        runtime.stopAll();

        verify(lifecycleManager, times(1)).stopAndRemove(eq("container-1"), isNull());
    }
}
