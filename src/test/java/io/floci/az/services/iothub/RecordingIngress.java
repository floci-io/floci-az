package io.floci.az.services.iothub;

import io.floci.az.services.iothub.mqtt.IotHubTelemetry;
import io.floci.az.services.iothub.routing.IotHubRouter;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Stands in for message routing in tests: it records the telemetry it is given, and, told to, refuses it instead.
 * Install it with {@code QuarkusMock.installMockForType(ingress, IotHubIngress.class)}; QuarkusMock needs a
 * subclass of the bean class, the router.
 */
final class RecordingIngress extends IotHubRouter {
    final BlockingQueue<IotHubTelemetry> received = new LinkedBlockingQueue<>();
    final AtomicInteger offered = new AtomicInteger();
    final AtomicInteger refuseNext = new AtomicInteger();
    volatile boolean refuseAll;

    RecordingIngress() {
        super(hub -> Optional.empty(), List.of());
    }

    @Override
    public void accept(IotHubTelemetry telemetry) {
        offered.incrementAndGet();
        if (refuseAll || refuseNext.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            throw new IllegalStateException("refused by the test");
        }
        received.add(telemetry);
    }

    IotHubTelemetry next() throws InterruptedException {
        IotHubTelemetry telemetry = received.poll(20, TimeUnit.SECONDS);
        assertNotNull(telemetry, "no telemetry reached the ingress");
        return telemetry;
    }
}
