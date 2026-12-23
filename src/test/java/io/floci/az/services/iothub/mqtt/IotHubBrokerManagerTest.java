package io.floci.az.services.iothub.mqtt;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.docker.ArtemisJavaArgs;
import io.floci.az.core.docker.ContainerBuilder;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.core.docker.ContainerSpec;
import io.floci.az.services.iothub.IotHubRef;
import io.floci.core.docker.CurrentContainerNetworkResolver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.ClosedByInterruptException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Broker starts on the lifecycle thread (queued behind a busy one, under way at shutdown) and the retried removal of
 * a stopped broker's container. No Docker: a loopback socket stands in for a started broker's AMQP port.
 */
@DisplayName("IoT Hub: the broker lifecycle")
class IotHubBrokerManagerTest {

    private final ContainerSpec spec = new ContainerSpec("artemis");
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);

    private final ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);

    private IotHubBrokerManager manager() {
        return manager(Optional.empty());
    }

    /** A manager whose every container is {@code container-id}; each test stubs how its start goes. */
    private IotHubBrokerManager manager(Optional<String> heap) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iothub().enabled()).thenReturn(true);
        when(config.services().iothub().mqtt().enabled()).thenReturn(true);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        when(config.services().iothub().mqtt().artemisHeap()).thenReturn(heap);
        when(containerBuilder.newContainer(any())).thenReturn(builder);
        when(builder.build()).thenReturn(spec);
        when(lifecycle.create(spec)).thenReturn("container-id");
        IotHubBrokerConfigGenerator generator = mock(IotHubBrokerConfigGenerator.class);
        when(generator.generate(anyString(), any(Long.class), anyString())).thenReturn("<configuration/>");
        return new IotHubBrokerManager(config, containerBuilder, lifecycle,
                mock(CurrentContainerNetworkResolver.class), generator, telemetry -> { });
    }

    /**
     * A start that succeeds against {@code broker}, whose container Docker removes only once {@code removable}.
     * Returns the threads that removed it, so a test can tell which trigger did.
     */
    private List<Thread> stubStartedBroker(ServerSocket broker, AtomicBoolean removable) {
        ContainerLifecycleManager.EndpointInfo endpoint = new ContainerLifecycleManager.EndpointInfo(
                broker.getInetAddress().getHostAddress(), broker.getLocalPort());
        when(lifecycle.startCreated("container-id", spec)).thenReturn(new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(IotHubBrokerConfigGenerator.MQTT_PORT, endpoint,
                        IotHubBrokerConfigGenerator.AMQP_PORT, endpoint)));
        List<Thread> removedBy = new CopyOnWriteArrayList<>();
        // A stale container found by name before a start is always gone.
        when(lifecycle.removeIfExistsAndConfirm(anyString())).thenAnswer(call -> {
            if (!"container-id".equals(call.getArgument(0))) {
                return true;
            }
            if (removable.get()) {
                removedBy.add(Thread.currentThread());
                return true;
            }
            return false;
        });
        return removedBy;
    }

    /**
     * Answers the readiness probe's AMQP protocol header and hangs up, so a start completes; the telemetry consumer
     * then reconnects quietly until its broker is stopped.
     */
    private static ServerSocket fakeBroker() throws IOException {
        ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread thread = new Thread(() -> {
            while (!server.isClosed()) {
                try (Socket socket = server.accept()) {
                    InputStream in = socket.getInputStream();
                    OutputStream out = socket.getOutputStream();
                    out.write(in.readNBytes(8));
                    out.flush();
                } catch (IOException closedOrDropped) {
                    // The server closed at the end of the test, or a client left early.
                }
            }
        }, "fake-iothub-broker");
        thread.setDaemon(true);
        thread.start();
        return server;
    }

    @Test
    void theBrokerGetsJavaArgsOnlyWhenAHeapIsSet() throws Exception {
        try (ServerSocket broker = fakeBroker()) {
            stubStartedBroker(broker, new AtomicBoolean(true));
            IotHubBrokerManager defaults = manager();
            try {
                defaults.hubWritten(new IotHubRef("AzureCloud", "hub1", 1)).get(10, TimeUnit.SECONDS);
                verify(builder, never()).withEnv(eq("JAVA_ARGS"), anyString());
            } finally {
                defaults.shutdown();
            }
            IotHubBrokerManager sized = manager(Optional.of("384m"));
            try {
                sized.hubWritten(new IotHubRef("AzureCloud", "hub1", 1)).get(10, TimeUnit.SECONDS);
                verify(builder).withEnv("JAVA_ARGS", ArtemisJavaArgs.withHeap("384m"));
            } finally {
                sized.shutdown();
            }
        }
    }

    @Test
    void aContainerDockerDidNotRemoveIsReportedUntilALaterStopRemovesIt() throws Exception {
        AtomicBoolean removable = new AtomicBoolean();
        try (ServerSocket broker = fakeBroker()) {
            List<Thread> removedBy = stubStartedBroker(broker, removable);
            IotHubBrokerManager manager = manager();
            try {
                manager.hubWritten(new IotHubRef("AzureCloud", "hub1", 1)).get(10, TimeUnit.SECONDS);
                assertTrue(manager.broker("hub1").isPresent(), "no broker: " + manager.problems());

                manager.hubDeleted("hub1").get(10, TimeUnit.SECONDS);
                assertEquals(Set.of("iothub/hub1/container-id"), manager.problems().keySet());

                removable.set(true);
                // Any stop tries again, even one of a hub with no broker.
                manager.hubDeleted("hub2").get(10, TimeUnit.SECONDS);
                assertEquals(1, removedBy.size(), "the later stop did not remove the container");
                assertEquals(Map.of(), manager.problems());
            } finally {
                manager.shutdown();
            }
        }
    }

    @Test
    void shutdownRemovesAContainerWhoseRetryIsStillQueued() throws Exception {
        AtomicBoolean removable = new AtomicBoolean();
        try (ServerSocket broker = fakeBroker()) {
            List<Thread> removedBy = stubStartedBroker(broker, removable);
            IotHubBrokerManager manager = manager();
            boolean shutDown = false;
            try {
                manager.hubWritten(new IotHubRef("AzureCloud", "hub1", 1)).get(10, TimeUnit.SECONDS);
                manager.hubDeleted("hub1").get(10, TimeUnit.SECONDS);
                // The failed removal queued a background retry, REMOVAL_RETRY_SECONDS away.
                assertEquals(Set.of("iothub/hub1/container-id"), manager.problems().keySet());

                removable.set(true);
                long started = System.nanoTime();
                manager.shutdown();
                shutDown = true;
                Duration took = Duration.ofNanos(System.nanoTime() - started);

                // Removed by shutdown on this thread, not by the queued retry, and without waiting for it.
                assertEquals(List.of(Thread.currentThread()), removedBy);
                assertTrue(took.toSeconds() < 5, "shutdown waited for the queued retry: " + took);
                assertEquals(Map.of(), manager.problems());
            } finally {
                if (!shutDown) {
                    manager.shutdown();
                }
            }
        }
    }

    @Test
    void aHubRecreatedBeforeItsQueuedStartRunsGetsItsOwnStart() throws Exception {
        when(lifecycle.removeIfExistsAndConfirm(anyString())).thenReturn(true);
        // The first start holds the lifecycle thread until released; every start then fails, as no broker answers.
        CountDownLatch busy = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(lifecycle.startCreated("container-id", spec)).thenAnswer(call -> {
            busy.countDown();
            release.await(10, TimeUnit.SECONDS);
            throw new IllegalStateException("no broker in this test");
        });
        IotHubBrokerManager manager = manager();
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

    @Test
    void aBrokerStartingAtShutdownLeavesNoContainer() throws Exception {
        CountDownLatch starting = new CountDownLatch(1);
        when(lifecycle.startCreated("container-id", spec)).thenAnswer(call -> {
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
        IotHubBrokerManager manager = manager();
        manager.hubWritten(new IotHubRef("AzureCloud", "hub1", 1));
        assertTrue(starting.await(10, TimeUnit.SECONDS), "the start did not reach the container's start");
        removed.clear();

        manager.shutdown();

        assertEquals(List.of("container-id"), removed);
    }
}
