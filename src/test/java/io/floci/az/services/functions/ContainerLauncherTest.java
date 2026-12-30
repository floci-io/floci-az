package io.floci.az.services.functions;

import com.sun.net.httpserver.HttpServer;
import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.docker.ContainerBuilder;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.core.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.az.core.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.az.services.functions.FunctionModels.FunctionDefinition;
import io.floci.core.docker.DockerHostResolver;
import io.floci.core.docker.RetryingTarCopier;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ContainerLauncherTest {

    private static final String CONTAINER_ID = "0123456789abcdef";

    @TempDir
    private Path code;

    private ContainerBuilder.Builder builder;
    private ContainerLifecycleManager lifecycleManager;
    private HttpServer functionsHost;
    private ContainerLauncher launcher;

    @BeforeEach
    void setUp() throws IOException {
        functionsHost = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        functionsHost.createContext("/admin/host/status", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        functionsHost.start();

        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any())).thenReturn(CONTAINER_ID);
        when(lifecycleManager.startCreated(eq(CONTAINER_ID), any())).thenReturn(new ContainerInfo(CONTAINER_ID,
                Map.of(80, new EndpointInfo("127.0.0.1", functionsHost.getAddress().getPort()))));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.docker().network()).thenReturn(Optional.of("fn-net"));
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        launcher = new ContainerLauncher(containerBuilder, lifecycleManager, mock(DockerHostResolver.class), config);

        Files.writeString(code.resolve("function.json"), "{}");
        Files.createDirectories(code.resolve("lib"));
        Files.writeString(code.resolve("lib/util.js"), "module.exports = 1;");
    }

    @AfterEach
    void stopFunctionsHost() {
        functionsHost.stop(0);
    }

    @Test
    void theContainerJoinsTheConfiguredNetwork() {
        launcher.launch(List.of(function("hello", false)));

        verify(builder).withDockerNetwork(Optional.of("fn-net"));
    }

    @Test
    void everyFunctionIsCopiedUnderItsNameBeforeTheContainerStarts() throws IOException {
        launcher.launch(List.of(function("hello", false)));

        ArgumentCaptor<RetryingTarCopier.TarWriter> archive =
                ArgumentCaptor.forClass(RetryingTarCopier.TarWriter.class);
        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager).copyFileToContainer(CONTAINER_ID, "{\"version\":\"2.0\"}",
                "/home/site/wwwroot/host.json");
        order.verify(lifecycleManager).copyArchiveToContainer(eq(CONTAINER_ID), anyString(), archive.capture());
        order.verify(lifecycleManager).startCreated(eq(CONTAINER_ID), any());
        Map<String, String> expected = Map.of(
                "home/site/wwwroot/hello/function.json", "755 {}",
                "home/site/wwwroot/hello/lib/util.js", "755 module.exports = 1;");
        assertEquals(expected, entries(archive.getValue()));
        assertEquals(expected, entries(archive.getValue()), "a retry must write the whole archive again");
    }

    @Test
    void aRootLayoutPackageIsTheAppRootAndBringsItsOwnHostJson() throws IOException {
        launcher.launch(List.of(function("hello", true)));

        ArgumentCaptor<RetryingTarCopier.TarWriter> archive =
                ArgumentCaptor.forClass(RetryingTarCopier.TarWriter.class);
        verify(lifecycleManager).copyArchiveToContainer(eq(CONTAINER_ID), anyString(), archive.capture());
        assertEquals(Map.of(
                "home/site/wwwroot/function.json", "755 {}",
                "home/site/wwwroot/lib/util.js", "755 module.exports = 1;"), entries(archive.getValue()));
        verify(lifecycleManager, never()).copyFileToContainer(anyString(), anyString(), anyString());
    }

    @Test
    void codeThatCannotBeCopiedFailsTheLaunchAndLeavesNoContainer() {
        RuntimeException refused = new RuntimeException("Failed to copy the code");
        doThrow(refused).when(lifecycleManager).copyArchiveToContainer(anyString(), anyString(), any());

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> launcher.launch(List.of(function("hello", false))));

        assertSame(refused, failure);
        verify(lifecycleManager, never()).startCreated(anyString(), any());
        verify(lifecycleManager).stopAndRemove(eq(CONTAINER_ID), isNull());
    }

    private FunctionDefinition function(String name, boolean rootLayout) {
        return new FunctionDefinition("app", name, "devstoreaccount1", "node", null, "index.handler", 30, Map.of(),
                code.toString(), Instant.EPOCH, rootLayout, null, null);
    }

    private static Map<String, String> entries(RetryingTarCopier.TarWriter writer) throws IOException {
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        writer.write(archive);
        Map<String, String> entries = new TreeMap<>();
        try (TarArchiveInputStream tar = new TarArchiveInputStream(new ByteArrayInputStream(archive.toByteArray()))) {
            TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) {
                entries.put(entry.getName(), Integer.toOctalString(entry.getMode() & 0777) + " "
                        + new String(tar.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return entries;
    }
}
