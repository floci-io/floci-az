package io.floci.az.services.iothub.mqtt;

import io.floci.az.services.iothub.IotHubModels.Device;
import io.floci.az.services.iothub.IotHubRef;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which registry changes end a connected device's session. */
@DisplayName("IoT Hub MQTT: the session table")
class IotHubMqttSessionsTest {

    private static final IotHubRef HUB = new IotHubRef("AzureCloud", "Hub1", 7);

    private final IotHubMqttSessions sessions = new IotHubMqttSessions();
    private final AtomicInteger closed = new AtomicInteger();

    private static Device device(String generation, String status, String primary, String secondary) {
        return new Device("d1", generation, 1, status, null, null, "sas", primary, secondary, null, null, false, null,
                List.of());
    }

    private IotHubMqttSessions.Session open(boolean primary, String signingKey) {
        IotHubMqttSessions.Session session = new IotHubMqttSessions.Session(HUB, "d1", "g1", primary, signingKey,
                closed::incrementAndGet);
        sessions.open(session);
        return session;
    }

    private void change(Optional<Device> device) {
        sessions.deviceChanged("hub1", 7, "d1", device);
    }

    @Test
    void aChangeThatKeepsTheSigningKeyKeepsTheSession() {
        open(true, "P");
        change(Optional.of(device("g1", "enabled", "P", "S2")));
        assertEquals(0, closed.get(), "a new secondary key leaves a primary-signed session alone");
        assertEquals(1, sessions.list().size());
    }

    @Test
    void losingTheSigningKeyEndsTheSession() {
        open(false, "S");
        change(Optional.of(device("g1", "enabled", "P2", "S2")));
        assertEquals(1, closed.get());
        assertTrue(sessions.list().isEmpty());
    }

    @Test
    void disablingDeletingOrRecreatingTheDeviceEndsTheSession() {
        open(true, "P");
        change(Optional.of(device("g1", "disabled", "P", "S")));
        open(true, "P");
        change(Optional.empty());
        open(true, "P");
        change(Optional.of(device("g2", "enabled", "P", "S")));
        assertEquals(3, closed.get());
    }

    @Test
    void anotherIncarnationOfTheHubIsAnotherRegistry() {
        open(true, "P");
        sessions.deviceChanged("hub1", 8, "d1", Optional.empty());
        assertEquals(0, closed.get());
    }

    @Test
    void aLateRecheckOfAnEarlierSessionLeavesItsReplacementAlone() {
        IotHubMqttSessions.Session first = open(true, "P");
        // The key is renewed, ending the first session; the device connects again with the new key.
        change(Optional.of(device("g1", "enabled", "P2", "S")));
        IotHubMqttSessions.Session second = open(true, "P2");
        // The first session's recheck read the device before the renewal, and lands now.
        sessions.recheck(first, Optional.of(device("g1", "enabled", "P", "S")));
        sessions.recheck(first, Optional.empty());
        assertEquals(1, closed.get());
        assertEquals(List.of(second), sessions.list());
    }

    @Test
    void aRecheckEndsItsOwnSessionWhenTheDeviceChangedBeforeItOpened() {
        IotHubMqttSessions.Session session = open(true, "P");
        sessions.recheck(session, Optional.of(device("g1", "enabled", "P2", "S")));
        assertEquals(1, closed.get());
        assertTrue(sessions.list().isEmpty());
    }

    @Test
    void connectingAgainEndsTheEarlierSession() {
        IotHubMqttSessions.Session first = open(true, "P");
        open(true, "P");
        assertEquals(1, closed.get());
        sessions.closed(first);
        assertEquals(1, sessions.list().size(), "the earlier session's close does not forget the newer one");
    }

    @Test
    void deletingTheHubEndsItsSessions() {
        open(true, "P");
        sessions.hubDeleted("HUB1");
        assertEquals(1, closed.get());
        assertTrue(sessions.list().isEmpty());
    }
}
