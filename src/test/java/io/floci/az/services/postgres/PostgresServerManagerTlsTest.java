package io.floci.az.services.postgres;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.directory.AzureDirectory;
import io.floci.az.core.docker.ContainerBuilder;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.core.docker.ContainerSpec;
import io.floci.az.core.tls.SidecarCertificates;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.PortAllocator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.MockedStatic;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The container and certificate of a server with {@code floci-az.services.postgres.tls-enabled}. */
class PostgresServerManagerTlsTest {

    private static final String CONTAINER_ID = "cid-tls";
    private static final String CONTAINER_NAME = "floci-az-pg-orders";
    private static final String AZURE_HOST_NAME = "orders.postgres.database.azure.com";
    private static final int HOST_PORT = 54321;

    private final ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
    private final ContainerLifecycleManager containers = mock(ContainerLifecycleManager.class);
    private final ContainerDetector detector = mock(ContainerDetector.class);
    private final PortAllocator ports = mock(PortAllocator.class);
    private final SidecarCertificates certificates = mock(SidecarCertificates.class);
    private final AzureDirectory directory = mock(AzureDirectory.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final PostgresServerManager manager = new PostgresServerManager();

    /** Readiness has its own test; here it would need a server listening on the container's address. */
    private MockedStatic<PostgresServerManager> readiness;

    @BeforeEach
    void setUp() {
        when(config.services().postgres().image()).thenReturn("postgres:test");
        when(config.services().postgres().tlsEnabled()).thenReturn(true);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        when(containerBuilder.newContainer(any())).thenReturn(builder);
        onNetwork("app-net");

        ContainerLifecycleManager.ContainerInfo info = new ContainerLifecycleManager.ContainerInfo(CONTAINER_ID,
                Map.of(5432, new ContainerLifecycleManager.EndpointInfo("localhost", HOST_PORT)));
        when(containers.create(any())).thenReturn(CONTAINER_ID);
        when(containers.startCreated(any(), any())).thenReturn(info);
        when(containers.createAndStart(any())).thenReturn(info);
        when(containers.execInContainer(any(), any(String[].class)))
                .thenReturn(new ContainerLifecycleManager.ExecResult(0, ""));
        when(certificates.issue(any()))
                .thenReturn(new SidecarCertificates.ServerCertificate("chain-pem", "key-pem", "ca-pem"));
        inCloud(CloudCatalog.PUBLIC_CLOUD);

        manager.config = config;
        manager.containerManager = containers;
        manager.containerBuilder = containerBuilder;
        manager.containerDetector = detector;
        manager.portAllocator = ports;
        manager.certificates = certificates;
        manager.directory = directory;
        readiness = mockStatic(PostgresServerManager.class);
    }

    @AfterEach
    void tearDown() {
        readiness.close();
    }

    @Test
    void theCertificateIsInPlaceBeforeTheContainerStartsAndTheCopiedKeyIsRemovedAfter() {
        manager.startServer(entry());

        InOrder order = inOrder(containers);
        order.verify(containers).create(any());
        ArgumentCaptor<Map<String, byte[]>> files = ArgumentCaptor.captor();
        order.verify(containers).copyFilesToContainer(eq(CONTAINER_ID), files.capture());
        order.verify(containers).startCreated(eq(CONTAINER_ID), any());
        order.verify(containers).execInContainer(CONTAINER_ID, "rm", "-f", "/tls/server.key");
        assertEquals("chain-pem", text(files.getValue(), "/tls/server.crt"));
        assertEquals("key-pem", text(files.getValue(), "/tls/server.key"));
        assertEquals("ca-pem", text(files.getValue(), "/tls/ca.crt"));
        assertEquals("""
                install -m 644 /tls/server.crt "$PGDATA/server.crt"
                install -m 600 /tls/server.key "$PGDATA/server.key"
                echo "ssl = on" >> "$PGDATA/postgresql.conf"
                """, text(files.getValue(), "/docker-entrypoint-initdb.d/00-floci-az-tls.sh"));
    }

    @Test
    void onTheHostTheServerIsReachedAtLocalhost() {
        PostgresState.ServerEntry started = manager.startServer(entry());

        assertEquals("localhost", started.fullyQualifiedDomainName());
        assertEquals(HOST_PORT, started.hostPort());
        verify(certificates).issue(List.of(AZURE_HOST_NAME));
    }

    /** The certificate cannot name the container, so a client that verifies it needs a name it does carry. */
    @Test
    void onASharedNetworkTheServerAnswersToItsAzureHostName() {
        when(detector.isRunningInContainer()).thenReturn(true);

        PostgresState.ServerEntry started = manager.startServer(entry());

        assertEquals(AZURE_HOST_NAME, started.fullyQualifiedDomainName());
        assertEquals(5432, started.hostPort());
        verify(builder).withNetworkAlias(AZURE_HOST_NAME);
        verify(certificates).issue(List.of(AZURE_HOST_NAME));
    }

    @Test
    void onTheDefaultBridgeWhichResolvesNoAliasTheHostIsTheContainerName() {
        when(detector.isRunningInContainer()).thenReturn(true);
        onNetwork(null);

        assertEquals(CONTAINER_NAME, manager.startServer(entry()).fullyQualifiedDomainName());
    }

    @Test
    void theHostNameFollowsTheCloudOfTheSubscription() {
        inCloud("AzureUSGovernment");

        manager.startServer(entry());

        verify(certificates).issue(List.of("orders.postgres.database.usgovcloudapi.net"));
    }

    @Test
    void inPublishedModeTheCertificateAlsoNamesTheDaemon() {
        when(containers.publishedEndpoints()).thenReturn(true);
        when(containers.daemonAddress()).thenReturn("10.0.0.7");

        assertEquals("10.0.0.7", manager.startServer(entry()).fullyQualifiedDomainName());
        verify(certificates).issue(List.of(AZURE_HOST_NAME, "10.0.0.7"));
    }

    @Test
    void aFailedCopyRemovesTheContainerAndReleasesThePort() {
        when(config.services().postgres().defaultPort()).thenReturn(5433);
        when(ports.allocateIfFree(anyInt())).thenReturn(OptionalInt.of(5433));
        doThrow(new IllegalStateException("copy failed")).when(containers).copyFilesToContainer(any(), any());

        assertThrows(IllegalStateException.class, () -> manager.startServer(entry()));

        verify(containers).removeIfExists(CONTAINER_ID);
        verify(containers, never()).startCreated(any(), any());
        verify(ports).release(5433);
    }

    @Test
    void withTlsOffTheContainerHasNoCertificateAndKeepsItsName() {
        when(config.services().postgres().tlsEnabled()).thenReturn(false);
        when(detector.isRunningInContainer()).thenReturn(true);

        assertEquals(CONTAINER_NAME, manager.startServer(entry()).fullyQualifiedDomainName());

        verify(containers, never()).copyFilesToContainer(any(), any());
        verifyNoInteractions(certificates, directory);
    }

    private void onNetwork(String network) {
        when(builder.build()).thenReturn(new ContainerSpec("postgres:test", CONTAINER_NAME, List.of(), null, null,
                null, Map.of(), List.of(), network, List.of(), List.of(), List.of(), Map.of(), null, false,
                null, List.of(), null, null, List.of()));
    }

    private void inCloud(String name) {
        when(directory.tenantOfSubscription("sub")).thenReturn("tenant");
        when(directory.cloudOfTenant("tenant")).thenReturn(CloudCatalog.forName(name).orElseThrow());
    }

    private static String text(Map<String, byte[]> files, String path) {
        return new String(files.get(path), StandardCharsets.UTF_8);
    }

    private static PostgresState.ServerEntry entry() {
        return new PostgresState.ServerEntry(
                "Orders", "sub", "rg", "eastus", "16", "pgadmin", "Original_Strong123!",
                "Standard_B1ms", "Burstable", 32, null, 0, null,
                Map.of(), Map.of(), Map.of(), Map.of(), Instant.now());
    }
}
