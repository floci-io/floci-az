package io.floci.az.services.iothub.mqtt;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.docker.ContainerBuilder;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.core.docker.ContainerSpec;
import io.floci.az.core.docker.CurrentContainerNetworkResolver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Broker starts queued behind a busy lifecycle thread. */
@DisplayName("IoT Hub: queued broker starts")
class IotHubBrokerManagerQueueTest {

    @Test
    void aHubRecreatedBeforeItsQueuedStartRunsGetsItsOwnStart() throws Exception {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iothub().enabled()).thenReturn(true);
        when(config.services().iothub().mqtt().enabled()).thenReturn(true);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        ContainerSpec spec = new ContainerSpec("artemis");
        when(containerBuilder.newContainer(any())).thenReturn(builder);
        when(builder.build()).thenReturn(spec);

        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.removeIfExistsAndConfirm(anyString())).thenReturn(true);
        when(lifecycle.create(spec)).thenReturn("container-id");
        // The first start holds the lifecycle thread until released; every start then fails, as no broker answers.
        CountDownLatch busy = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(lifecycle.startCreated("container-id", spec)).thenAnswer(call -> {
            busy.countDown();
            release.await(10, TimeUnit.SECONDS);
            throw new IllegalStateException("no broker in this test");
        });
        IotHubBrokerConfigGenerator generator = mock(IotHubBrokerConfigGenerator.class);
        when(generator.generate(anyString(), any(Long.class), anyString())).thenReturn("<configuration/>");

        IotHubBrokerManager manager = new IotHubBrokerManager(config, containerBuilder, lifecycle,
                mock(CurrentContainerNetworkResolver.class), generator, telemetry -> { });
        try {
            manager.hubWritten(new IotHubRef("AzureCloud", "busy-hub", 1));
            assertTrue(busy.await(10, TimeUnit.SECONDS), "the first start did not begin");

            manager.hubWritten(new IotHubRef("AzureCloud", "hub1", 1));
            manager.hubDeleted("hub1");
            Future<?> recreated = manager.hubWritten(new IotHubRef("AzureCloud", "hub1", 2));
            assertFalse(recreated.isDone(), "the recreated hub's start was dropped as already queued");

            release.countDown();
            recreated.get(10, TimeUnit.SECONDS);
            // The busy hub's start and the recreated hub's: the deleted incarnation's queued start was withdrawn.
            verify(lifecycle, times(2)).create(spec);
        } finally {
            manager.shutdown();
        }
    }
}
