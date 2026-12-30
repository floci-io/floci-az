package io.floci.az.services.web;

import com.sun.net.httpserver.HttpServer;
import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.docker.ContainerBuilder;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.core.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.az.core.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.az.services.web.WebSiteRuntimeManager.Launch;
import io.floci.core.docker.RetryingTarCopier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.when;

/** The runtime reads the site again under the site's lock, so a request that waited acts on the site as it is now. */
class WebSiteRuntimeManagerTest {

    private static final ArmResourceId ID = ArmResourceId.parse(
        "/subscriptions/sub/resourceGroups/rg/providers/Microsoft.Web/sites/shop").orElseThrow();
    private static final HostedSite SITE =
        new HostedSite(ID, "shop", "eastus", true, false, false, "DOCKER|nginx", null, Map.of(), Map.of(), null);
    private static final Launch LAUNCH =
        new Launch(SITE, new WebSiteContainer("nginx", 80, List.of(), List.of()));

    private static final String PACKAGE_URL = "https://acct.blob.core.windows.net/pkgs/app.zip?sig=secret";
    private static final Launch URL_LAUNCH = new Launch(SITE,
        new WebSiteContainer("node:20", 8080, List.of(), List.of("sh", "-c", "node server.js"), null, PACKAGE_URL));
    private static final Launch CODE_LAUNCH = new Launch(SITE,
        new WebSiteContainer("node:20", 8080, List.of(), List.of("sh", "-c", "node server.js"), "d1", null));

    private final AtomicReference<String> warmupPath = new AtomicReference<>();
    private HttpServer listening;
    private EmulatorConfig config;
    private ContainerLifecycleManager lifecycleManager;
    private WebSitePackageStore packages;
    private WebSitePackageSource packageSource;
    private WebSiteRuntimeManager runtime;

    @BeforeEach
    void setUp() throws Exception {
        // A site that answers 404 to everything: the warmup passes on any response.
        listening = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        listening.createContext("/", exchange -> {
            warmupPath.set(exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        listening.start();
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.docker().network()).thenReturn(Optional.empty());
        when(config.services().appService().startTimeoutSeconds()).thenReturn(5);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        when(containerBuilder.newContainer(any())).thenReturn(mock(ContainerBuilder.Builder.class, RETURNS_SELF));
        lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any())).thenReturn("container-1");
        when(lifecycleManager.startCreated(eq("container-1"), any())).thenReturn(new ContainerInfo("container-1",
            Map.of(80, new EndpointInfo("127.0.0.1", listening.getAddress().getPort()),
                8080, new EndpointInfo("127.0.0.1", listening.getAddress().getPort()))));
        packages = mock(WebSitePackageStore.class);
        packageSource = mock(WebSitePackageSource.class);
        runtime = new WebSiteRuntimeManager(containerBuilder, lifecycleManager, config, packages, packageSource);
    }

    @AfterEach
    void tearDown() throws Exception {
        listening.stop(0);
    }

    @Test
    void aRunningSiteKeepsItsContainer() {
        Optional<EndpointInfo> first = runtime.endpoint(ID, () -> Optional.of(LAUNCH));
        Optional<EndpointInfo> second = runtime.endpoint(ID, () -> Optional.of(LAUNCH));

        assertEquals(first, second);
        verify(lifecycleManager, times(1)).create(any());
    }

    @Test
    void aSiteIsReadyWhenItAnswersTheWarmupWithAnyStatus() {
        assertTrue(runtime.endpoint(ID, () -> Optional.of(LAUNCH)).isPresent());

        assertEquals("/robots933456.txt", warmupPath.get());
    }

    @Test
    void aPortThatAcceptsButNeverAnswersHttpIsNotReady() throws Exception {
        when(config.services().appService().startTimeoutSeconds()).thenReturn(1);
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            when(lifecycleManager.startCreated(eq("container-1"), any())).thenReturn(new ContainerInfo("container-1",
                Map.of(80, new EndpointInfo("127.0.0.1", silent.getLocalPort()))));

            IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> runtime.endpoint(ID, () -> Optional.of(LAUNCH)));

            assertTrue(failure.getMessage().contains("did not answer HTTP"), failure.getMessage());
            verify(lifecycleManager).stopAndRemove(eq("container-1"), isNull());
        }
    }

    @Test
    void aWarmupAnswerIsInWithItsHeadersWhateverItsBodyDoes() throws Exception {
        HttpServer stalling = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        CountDownLatch release = new CountDownLatch(1);
        stalling.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write('x');
            exchange.getResponseBody().flush();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        stalling.start();
        try {
            when(lifecycleManager.startCreated(eq("container-1"), any())).thenReturn(new ContainerInfo("container-1",
                Map.of(80, new EndpointInfo("127.0.0.1", stalling.getAddress().getPort()))));

            assertTimeoutPreemptively(Duration.ofSeconds(4),
                () -> assertTrue(runtime.endpoint(ID, () -> Optional.of(LAUNCH)).isPresent()));
        } finally {
            release.countDown();
            stalling.stop(0);
        }
    }

    @Test
    void theStartTimeLimitSettingReplacesTheDefaultWithinAppServicesRange() {
        assertEquals(Duration.ofSeconds(60), WebSiteRuntimeManager.startTimeLimit(SITE, 60));
        assertEquals(Duration.ofSeconds(600), WebSiteRuntimeManager.startTimeLimit(withSetting(" 600 "), 60));
        assertEquals(Duration.ofSeconds(10), WebSiteRuntimeManager.startTimeLimit(withSetting("1"), 60));
        assertEquals(Duration.ofSeconds(1800), WebSiteRuntimeManager.startTimeLimit(withSetting("99999"), 60));
        assertEquals(Duration.ofSeconds(60), WebSiteRuntimeManager.startTimeLimit(withSetting("soon"), 60));
    }

    private static HostedSite withSetting(String startTimeLimit) {
        return new HostedSite(ID, "shop", "eastus", true, false, false, "NODE|20-lts", null,
            Map.of(WebSiteRuntimeManager.START_TIME_LIMIT_SETTING, startTimeLimit), Map.of(), "d1");
    }

    @Test
    void aSiteGoneByTheTimeTheLockIsHeldStartsNothingAndStopsWhatRan() {
        runtime.endpoint(ID, () -> Optional.of(LAUNCH));

        Optional<EndpointInfo> endpoint = runtime.endpoint(ID, Optional::empty);

        assertEquals(Optional.empty(), endpoint);
        verify(lifecycleManager, times(1)).create(any());
        verify(lifecycleManager).stopAndRemove(eq("container-1"), isNull());
    }

    @Test
    void aSiteGoneBeforeItEverRanStartsNothing() {
        assertEquals(Optional.empty(), runtime.endpoint(ID, Optional::empty));

        verify(lifecycleManager, never()).create(any());
    }

    @Test
    void aCodeSiteGetsItsPackageCopiedInBeforeItStarts() throws Exception {
        when(packages.exists(ID, "d1")).thenReturn(true);
        when(packages.open(ID, "d1")).thenAnswer(call -> new ByteArrayInputStream(new byte[] {1, 2, 3}));
        ArgumentCaptor<RetryingTarCopier.TarWriter> archive =
            ArgumentCaptor.forClass(RetryingTarCopier.TarWriter.class);

        runtime.endpoint(ID, () -> Optional.of(CODE_LAUNCH));

        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager).create(any());
        order.verify(lifecycleManager).copyArchiveToContainer(eq("container-1"), any(), archive.capture());
        order.verify(lifecycleManager).startCreated(eq("container-1"), any());
        assertArrayEquals(new byte[] {1, 2, 3}, written(archive.getValue()));
        assertArrayEquals(new byte[] {1, 2, 3}, written(archive.getValue()), "a retry reads the package again");
    }

    @Test
    void aCodeSiteWhosePackageIsGoneDoesNotStartAndLeavesNoContainer() {
        when(packages.exists(ID, "d1")).thenReturn(false);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
            () -> runtime.endpoint(ID, () -> Optional.of(CODE_LAUNCH)));

        assertTrue(failure.getMessage().contains("deploy the site again"), failure.getMessage());
        verify(lifecycleManager, never()).startCreated(any(), any());
        verify(lifecycleManager).stopAndRemove(eq("container-1"), isNull());
    }

    @Test
    void aPackageUrlIsFetchedCopiedInAndNotKept() throws Exception {
        InputStream zip = new ByteArrayInputStream(new byte[] {1});
        when(packageSource.open(PACKAGE_URL)).thenReturn(zip);
        when(packages.open(eq(ID), any())).thenReturn(new ByteArrayInputStream(new byte[] {2}));
        ArgumentCaptor<RetryingTarCopier.TarWriter> archive =
            ArgumentCaptor.forClass(RetryingTarCopier.TarWriter.class);

        runtime.endpoint(ID, () -> Optional.of(URL_LAUNCH));

        ArgumentCaptor<String> fetchId = ArgumentCaptor.forClass(String.class);
        InOrder order = inOrder(packages, lifecycleManager);
        order.verify(packages).save(eq(ID), fetchId.capture(), eq(zip));
        order.verify(lifecycleManager).copyArchiveToContainer(eq("container-1"), any(), archive.capture());
        order.verify(packages).remove(ID, fetchId.getValue());
        order.verify(lifecycleManager).startCreated(eq("container-1"), any());
        verify(packages, never()).exists(any(), any());
        assertArrayEquals(new byte[] {2}, written(archive.getValue()));
        verify(packages).open(ID, fetchId.getValue());
    }

    @Test
    void aPackageUrlThatCannotBeFetchedFailsTheStartAndLeavesNothing() throws Exception {
        when(packageSource.open(PACKAGE_URL)).thenThrow(new IOException("the blob does not exist"));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
            () -> runtime.endpoint(ID, () -> Optional.of(URL_LAUNCH)));

        assertTrue(failure.getMessage().contains("WEBSITE_RUN_FROM_PACKAGE"), failure.getMessage());
        verify(packages).remove(eq(ID), any());
        verify(lifecycleManager, never()).startCreated(any(), any());
        verify(lifecycleManager).stopAndRemove(eq("container-1"), isNull());
    }

    @Test
    void aContainerSiteCopiesNoPackage() {
        runtime.endpoint(ID, () -> Optional.of(LAUNCH));

        verify(lifecycleManager, never()).copyArchiveToContainer(any(), any(), any());
        verify(packages, never()).exists(any(), any());
    }

    @Test
    void stopAllStopsEveryRunningSite() {
        runtime.endpoint(ID, () -> Optional.of(LAUNCH));

        runtime.stopAll();
        runtime.stopAll();

        verify(lifecycleManager, times(1)).stopAndRemove(eq("container-1"), isNull());
    }

    private static byte[] written(RetryingTarCopier.TarWriter archive) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        archive.write(out);
        return out.toByteArray();
    }
}
