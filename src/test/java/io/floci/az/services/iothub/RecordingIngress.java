package io.floci.az.services.iothub;

import io.floci.az.services.iothub.mqtt.IotHubIngress;
import io.floci.az.services.iothub.mqtt.IotHubTelemetry;
import io.floci.az.services.iothub.routing.IotHubRouter;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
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
    /** Every message offered, refused or not, in the order offered. */
    final List<IotHubTelemetry> offers = new CopyOnWriteArrayList<>();
    /** When each of {@link #offers} arrived, by {@link System#nanoTime()}: timed where the broker offers, not read. */
    final List<Long> offeredAt = new CopyOnWriteArrayList<>();
    final AtomicInteger refuseNext = new AtomicInteger();
    volatile boolean refuseAll;
    /** Where an accepted message also goes, such as a real router; none when null. */
    volatile IotHubIngress forward;
    /** How many of the next messages to refuse after forwarding them, as a destination that fails late would. */
    final AtomicInteger refuseNextAfterForward = new AtomicInteger();

    RecordingIngress() {
        super(hub -> Optional.empty(), List.of());
    }

    @Override
    public void accept(IotHubTelemetry telemetry) throws Exception {
        offered.incrementAndGet();
        offeredAt.add(System.nanoTime());
        offers.add(telemetry);
        if (refuseAll || refuseNext.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            throw new IllegalStateException("refused by the test");
        }
        IotHubIngress next = forward;
        if (next != null) {
            next.accept(telemetry);
            if (refuseNextAfterForward.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                throw new IllegalStateException("refused by the test after it was routed");
            }
        }
        received.add(telemetry);
    }

    IotHubTelemetry next() throws InterruptedException {
        IotHubTelemetry telemetry = received.poll(20, TimeUnit.SECONDS);
        assertNotNull(telemetry, "no telemetry reached the ingress");
        return telemetry;
    }
}
