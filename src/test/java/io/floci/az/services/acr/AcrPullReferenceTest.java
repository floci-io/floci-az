package io.floci.az.services.acr;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.StoredObject;
import io.floci.az.core.arm.GlobalNameRegistry;
import io.floci.az.core.cloud.CloudDefaults;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Where the Docker daemon pulls an image that names an emulated registry's login server from. */
class AcrPullReferenceTest {

    private static final String DIGEST = "sha256:" + "a".repeat(64);

    private EmulatorConfig config;
    private AcrRegistryManager registryManager;
    private AcrHandler handler;

    @BeforeEach
    void createRegistry() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().acr().enabled()).thenReturn(true);
        when(config.services().acr().mocked()).thenReturn(true);
        registryManager = mock(AcrRegistryManager.class);
        when(registryManager.publishedPort()).thenReturn(5001);
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.<StoredObject>create("acr")).thenReturn(new InMemoryStorage<>());
        handler = new AcrHandler(config, registryManager, mock(AcrTokenService.class), mock(AcrRegistryProxy.class),
                storageFactory, mock(GlobalNameRegistry.class), mock(CloudDefaults.class));

        byte[] body = "{\"location\":\"eastus\",\"sku\":{\"name\":\"Basic\"}}".getBytes(StandardCharsets.UTF_8);
        int status = handler.handle(new AzureRequest("PUT", "", "acr",
                "subscriptions/sub/resourceGroups/rg/providers/Microsoft.ContainerRegistry/registries/CrRepro",
                null, new ByteArrayInputStream(body), Map.of(), null, false)).getStatus();
        assertEquals(201, status);
        when(config.services().acr().mocked()).thenReturn(false);
    }

    @AfterEach
    void stopPoller() {
        handler.shutdown();
    }

    @ParameterizedTest
    @CsvSource({
            "crrepro.azurecr.io/web:v1,         localhost:5001/crrepro/web:v1",
            "crrepro.azurecr.io/web,            localhost:5001/crrepro/web",
            "crrepro.azurecr.io/team/api/web:1, localhost:5001/crrepro/team/api/web:1",
            "CrRepro.AzureCR.io/web:V1,         localhost:5001/crrepro/web:V1"
    })
    void anImageOfAnEmulatedRegistryIsPulledFromThePublishedPort(String image, String expected) {
        assertEquals(expected, handler.pullReference(image));
    }

    @Test
    void aDigestIsKept() {
        assertEquals("localhost:5001/crrepro/web@" + DIGEST,
                handler.pullReference("crrepro.azurecr.io/web@" + DIGEST));
    }

    @Test
    void theRegistryIsStartedBeforeItsPortIsRead() {
        handler.pullReference("crrepro.azurecr.io/web:v1");

        InOrder order = inOrder(registryManager);
        order.verify(registryManager).ensureStarted();
        order.verify(registryManager).publishedPort();
    }

    @Test
    void aRegistryThatCannotStartFailsThePull() {
        doThrow(new IllegalStateException("no Docker")).when(registryManager).ensureStarted();

        assertThrows(IllegalStateException.class, () -> handler.pullReference("crrepro.azurecr.io/web:v1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "nginx:alpine",
            "library/nginx",
            "mcr.microsoft.com/k8se/quickstart:latest",
            "localhost:5001/crrepro/web:v1",
            "realone.azurecr.io/web:v1",
            "crrepro.azurecr.io.example.com/web:v1",
            "crrepro.azurecr.io",
            "docker.io/crrepro.azurecr.io/web:v1"
    })
    void anyOtherImageIsLeftAloneAndStartsNothing(String image) {
        assertEquals(image, handler.pullReference(image));
        verify(registryManager, never()).ensureStarted();
    }

    @Test
    void mockedRegistriesHoldNoImagesSoTheReferenceIsLeftAlone() {
        when(config.services().acr().mocked()).thenReturn(true);

        assertEquals("crrepro.azurecr.io/web:v1", handler.pullReference("crrepro.azurecr.io/web:v1"));
        verify(registryManager, never()).ensureStarted();
    }

    @Test
    void aDisabledServiceLeavesTheReferenceAlone() {
        when(config.services().acr().enabled()).thenReturn(false);

        assertEquals("crrepro.azurecr.io/web:v1", handler.pullReference("crrepro.azurecr.io/web:v1"));
        verify(registryManager, never()).ensureStarted();
    }
}
