package io.floci.az.services.iothub.mqtt;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.docker.ContainerBuilder;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.core.docker.ContainerSpec;
import io.floci.az.core.docker.CurrentContainerNetworkResolver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.channels.ClosedByInterruptException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A broker still starting when floci-az shuts down is removed, though shutdown interrupts its start. */
@DisplayName("IoT Hub: shutdown during a broker start")
class IotHubBrokerManagerShutdownTest {

    @Test
    void aBrokerStartingAtShutdownLeavesNoContainer() throws Exception {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iothub().enabled()).thenReturn(true);
        when(config.services().iothub().mqtt().enabled()).thenReturn(true);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        ContainerSpec spec = new ContainerSpec("artemis");
        when(containerBuilder.newContainer(any())).thenReturn(builder);
        when(builder.build()).thenReturn(spec);

        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.create(spec)).thenReturn("container-id");
        CountDownLatch starting = new CountDownLatch(1);
        when(lifecycle.startCreated(eq("container-id"), eq(spec))).thenAnswer(call -> {
            starting.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                // As Docker's client fails when shutdown interrupts it: the interrupt stays set.
                Thread.currentThread().interrupt();
                throw new IllegalStateException(new ClosedByInterruptException());
            }
            return null;
        });
        // Docker cannot be reached from an interrupted thread: the removal fails there and works elsewhere.
        List<String> removed = new CopyOnWriteArrayList<>();
        when(lifecycle.removeIfExistsAndConfirm(anyString())).thenAnswer(call -> {
            if (Thread.currentThread().isInterrupted()) {
                return false;
            }
            removed.add(call.getArgument(0));
            return true;
        });
        IotHubBrokerConfigGenerator generator = mock(IotHubBrokerConfigGenerator.class);
        when(generator.generate(anyString(), any(Long.class), anyString())).thenReturn("<configuration/>");

        IotHubBrokerManager manager = new IotHubBrokerManager(config, containerBuilder, lifecycle,
                mock(CurrentContainerNetworkResolver.class), generator, telemetry -> { });
        manager.hubWritten(new IotHubRef("AzureCloud", "hub1", 1));
        assertTrue(starting.await(10, TimeUnit.SECONDS), "the start did not reach the container's start");
        removed.clear();

        manager.shutdown();

        assertEquals(List.of("container-id"), removed);
    }
}
