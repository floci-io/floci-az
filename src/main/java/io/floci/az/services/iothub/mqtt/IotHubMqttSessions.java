package io.floci.az.services.iothub.mqtt;

import io.floci.az.services.iothub.IotHubModels.Device;
import io.floci.az.services.iothub.IotHubRef;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * The devices connected over MQTT, one session per hub incarnation and device, so floci-az can end a session when
 * what authorized it stops holding: the device is deleted, created again, disabled, or loses the key its token was
 * signed with, or the hub is deleted. A session signed with a key that is still the device's survives a change to
 * the other key. The token's expiry ends a session too; the front door times that.
 *
 * <p>A key is held in memory only, to tell whether it changed, and is never logged.
 */
@ApplicationScoped
public class IotHubMqttSessions {

    private static final Logger LOG = Logger.getLogger(IotHubMqttSessions.class);

    /**
     * One connected device.
     *
     * @param hub          the hub incarnation it connected to
     * @param deviceId     the device
     * @param generationId the device's generation when it connected
     * @param primaryKey   true when its token was signed with the primary key, false for the secondary
     * @param signingKey   the key that signed its token, as the device held it then
     * @param close        ends the connection
     */
    public record Session(IotHubRef hub, String deviceId, String generationId, boolean primaryKey, String signingKey,
                          Runnable close) {

        /** Whether {@code device}, as it is now, still authorizes this session. */
        boolean authorizedBy(Device device) {
            return device.generationId().equals(generationId)
                    && device.enabled()
                    && device.usesSas()
                    && Objects.equals(primaryKey ? device.primaryKey() : device.secondaryKey(), signingKey);
        }

        @Override
        public String toString() {
            return "Session[" + hub.name() + "/" + deviceId + "]";
        }
    }

    private record Key(String hub, int incarnation, String deviceId) {
        static Key of(IotHubRef hub, String deviceId) {
            return new Key(hub.name().toLowerCase(Locale.ROOT), hub.incarnation(), deviceId);
        }
    }

    private final Map<Key, Session> sessions = new ConcurrentHashMap<>();

    /** Registers {@code session}, ending the one the same device had on the same hub. */
    public void open(Session session) {
        Session replaced = sessions.put(Key.of(session.hub(), session.deviceId()), session);
        if (replaced != null && replaced != session) {
            LOG.infov("IoT hub {0}: device {1} connected again; its earlier MQTT session ends",
                    session.hub().name(), session.deviceId());
            replaced.close().run();
        }
    }

    /** Forgets {@code session} once its connection has closed, unless a newer one replaced it. */
    public void closed(Session session) {
        sessions.remove(Key.of(session.hub(), session.deviceId()), session);
    }

    /**
     * Ends the session of {@code deviceId} on the hub {@code hubName} incarnation {@code incarnation} unless
     * {@code device}, as the registry now holds it, still authorizes it.
     *
     * @param device the device after the change; empty when it was deleted
     */
    public void deviceChanged(String hubName, int incarnation, String deviceId, Optional<Device> device) {
        Session session = sessions.get(new Key(hubName.toLowerCase(Locale.ROOT), incarnation, deviceId));
        if (session != null) {
            recheck(session, device);
        }
    }

    /**
     * Ends {@code session} unless {@code device}, as the registry now holds it, still authorizes it. Only that
     * session: one that replaced it is checked against its own registry read, which may have seen a newer key.
     *
     * @param device the device as read after the session opened; empty when it was deleted
     */
    public void recheck(Session session, Optional<Device> device) {
        if ((device.isEmpty() || !session.authorizedBy(device.get()))
                && sessions.remove(Key.of(session.hub(), session.deviceId()), session)) {
            LOG.infov("IoT hub {0}: device {1} {2}; its MQTT session ends", session.hub().name(), session.deviceId(),
                    device.isEmpty() ? "was deleted" : "no longer authorizes its connection");
            session.close().run();
        }
    }

    /** Ends every session on any incarnation of the hub {@code hubName}: it was deleted. */
    public void hubDeleted(String hubName) {
        String name = hubName.toLowerCase(Locale.ROOT);
        endWhere(key -> key.hub().equals(name));
    }

    /** Ends every session: {@code POST /_floci/state/reset}, or shutdown. */
    public void closeAll() {
        endWhere(key -> true);
    }

    /** The sessions open now. */
    public List<Session> list() {
        return List.copyOf(sessions.values());
    }

    private void endWhere(Predicate<Key> doomed) {
        for (Map.Entry<Key, Session> entry : List.copyOf(sessions.entrySet())) {
            if (doomed.test(entry.getKey()) && sessions.remove(entry.getKey(), entry.getValue())) {
                entry.getValue().close().run();
            }
        }
    }
}
