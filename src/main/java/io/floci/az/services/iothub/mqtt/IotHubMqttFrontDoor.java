package io.floci.az.services.iothub.mqtt;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.ServiceHealth;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudSuffix;
import io.floci.az.core.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.az.core.tls.SidecarCertificates;
import io.floci.az.services.iothub.IotHubArmService;
import io.floci.az.services.iothub.IotHubDevices;
import io.floci.az.services.iothub.IotHubModels.Device;
import io.floci.az.services.iothub.IotHubSas;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.net.NetClient;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.NetSocket;
import io.vertx.core.net.PemKeyCertOptions;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * The TLS endpoint devices connect to over MQTT, as they connect to {@code {hub}.azure-devices.net:8883}.
 *
 * <p>It terminates TLS with a certificate from the emulator CA, which {@code /_floci/tls-cert} serves, and finds
 * the hub by the name the device asked for (SNI), or by the host in its user name when it sent none. It reads the
 * CONNECT packet and nothing after it:
 * <ul>
 *   <li>user name {@code {hub host}/{deviceId}/?api-version=...}, naming the same hub;</li>
 *   <li>client identifier equal to the device ID;</li>
 *   <li>password a SAS token for {@code {hub host}/devices/{deviceId}}, signed with one of the device's keys, from
 *       an enabled device of the hub's registry ({@link IotHubSas#checkDevice}).</li>
 * </ul>
 * A connection that fails a check gets a CONNACK refusal and is closed; floci-az answers it, so the broker never
 * sees it. One that passes is forwarded to the hub's broker with its CONNECT minus the password, and the two
 * sockets are piped from then on. The front door keeps the session ({@link IotHubMqttSessions}) and ends it at the
 * token's expiry, or when the registry revokes what authorized it.
 *
 * <p>Neither the token nor a key is logged.
 */
@ApplicationScoped
public class IotHubMqttFrontDoor implements ServiceHealth {

    private static final Logger LOG = Logger.getLogger(IotHubMqttFrontDoor.class);
    /** How long a connection may take to send its CONNECT. */
    static final long CONNECT_TIMEOUT_MS = 30_000;
    /** The largest CONNECT read: a token, a user name and a will fit well within it. */
    static final int MAX_CONNECT_BYTES = 64 * 1024;
    /** The longest user name accepted: Azure's, with the longest host name and device ID, fits well within it. */
    static final int MAX_USER_NAME_CHARS = 4096;
    /** How much of a device-chosen value a log line holds. */
    private static final int MAX_LOGGED_CHARS = 256;

    /** The host name suffixes of every cloud's hubs, with their leading dot: {@code .azure-devices.net}. */
    private static final List<String> HUB_SUFFIXES = CloudCatalog.all().stream()
            .flatMap(cloud -> cloud.suffix(CloudSuffix.IOTHUB).stream())
            .map(suffix -> "." + suffix.toLowerCase(Locale.ROOT))
            .distinct()
            .toList();

    private final EmulatorConfig config;
    private final Vertx vertx;
    private final SidecarCertificates certificates;
    private final IotHubArmService arm;
    private final IotHubDevices devices;
    private final IotHubBrokerManager brokers;
    private final IotHubMqttSessions sessions;

    private NetServer server;
    private NetClient client;
    private volatile String problem;
    private volatile String caPem;

    @Inject
    public IotHubMqttFrontDoor(EmulatorConfig config, Vertx vertx, SidecarCertificates certificates,
                               IotHubArmService arm, IotHubDevices devices, IotHubBrokerManager brokers,
                               IotHubMqttSessions sessions) {
        this.config = config;
        this.vertx = vertx;
        this.certificates = certificates;
        this.arm = arm;
        this.devices = devices;
        this.brokers = brokers;
        this.sessions = sessions;
    }

    /**
     * Opens the port, unless MQTT ingress is off. Without floci-az TLS the certificate comes from a CA held in
     * memory, which no device can fetch, so that is logged as a warning.
     */
    public void start() {
        if (!brokers.enabled()) {
            return;
        }
        try {
            listen();
        } catch (RuntimeException e) {
            problem = "could not start: " + e.getMessage();
            LOG.errorv(e, "IoT Hub MQTT: {0}", problem);
        }
    }

    private void listen() {
        if (!config.tls().enabled()) {
            LOG.warn("IoT Hub MQTT: floci-az TLS is off, so devices get a certificate from an in-memory CA they cannot"
                    + " fetch. Set FLOCI_AZ_TLS_ENABLED=true and have devices trust the CA /_floci/tls-cert serves.");
        }
        List<String> hosts = HUB_SUFFIXES.stream().map(suffix -> "*" + suffix).toList();
        SidecarCertificates.ServerCertificate certificate = certificates.issue(hosts);
        caPem = certificate.caPem();
        NetServerOptions options = new NetServerOptions()
                .setHost("0.0.0.0")
                .setPort(config.services().iothub().mqtt().port())
                .setSsl(true)
                .setSni(true)
                .setPemKeyCertOptions(new PemKeyCertOptions()
                        .setCertValue(Buffer.buffer(certificate.chainPem()))
                        .setKeyValue(Buffer.buffer(certificate.privateKeyPem())));
        client = vertx.createNetClient();
        server = vertx.createNetServer(options).connectHandler(socket -> new Connection(socket).start());
        try {
            server.listen().toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
            problem = null;
            LOG.infov("IoT Hub MQTT: devices connect over TLS on port {0}", String.valueOf(server.actualPort()));
        } catch (Exception e) {
            problem = "could not listen on port " + config.services().iothub().mqtt().port() + ": "
                    + (e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
            LOG.errorv("IoT Hub MQTT: {0}", problem);
        }
    }

    /** The CA that signed the front door's certificate, which devices trust; null before it starts. */
    public String caPem() {
        return caPem;
    }

    /** The port devices connect to, once listening; 0 otherwise. */
    public int port() {
        return server == null ? 0 : server.actualPort();
    }

    @Override
    public Map<String, String> problems() {
        String current = problem;
        return current == null ? Map.of() : Map.of("iothub/mqtt", "IoT Hub MQTT is unavailable: " + current);
    }

    @PreDestroy
    void stop() {
        sessions.closeAll();
        if (server != null) {
            server.close();
        }
        if (client != null) {
            client.close();
        }
    }

    /**
     * What the CONNECT asks for, once checked.
     *
     * @param refusal the CONNACK return code to refuse with, or 0 to accept
     * @param reason  why, for the log
     */
    record Verdict(int refusal, String reason, IotHubRef hub, IotHubBrokerManager.Broker broker,
                           Device device, IotHubSas.DeviceCheck check) {
        static Verdict refuse(int code, String reason) {
            return new Verdict(code, reason, null, null, null, null);
        }
    }

    /**
     * Checks a CONNECT for the hub named {@code host}. Runs off the event loop: it reads the registry.
     */
    Verdict check(String host, IotHubMqttConnect connect, Instant now) {
        if (connect.protocolLevel() != IotHubMqttConnect.MQTT_3_1_1) {
            return Verdict.refuse(IotHubMqttConnect.UNACCEPTABLE_PROTOCOL_VERSION,
                    "MQTT protocol level " + connect.protocolLevel() + " is not served; IoT Hub speaks MQTT 3.1.1");
        }
        if (connect.username() == null || connect.password() == null) {
            return Verdict.refuse(IotHubMqttConnect.BAD_USER_NAME_OR_PASSWORD,
                    "the CONNECT carries no user name or no password");
        }
        if (connect.username().length() > MAX_USER_NAME_CHARS) {
            return Verdict.refuse(IotHubMqttConnect.BAD_USER_NAME_OR_PASSWORD,
                    "the user name is over " + MAX_USER_NAME_CHARS + " characters");
        }
        String[] user = connect.username().split("/", 3);
        if (user.length < 2 || user[0].isEmpty() || user[1].isEmpty()) {
            return Verdict.refuse(IotHubMqttConnect.BAD_USER_NAME_OR_PASSWORD,
                    "the user name is not {hub host}/{deviceId}/?api-version=...");
        }
        String userHost = user[0].toLowerCase(Locale.ROOT);
        String hubHost = host == null ? userHost : host.toLowerCase(Locale.ROOT);
        if (!userHost.equals(hubHost)) {
            return Verdict.refuse(IotHubMqttConnect.NOT_AUTHORIZED,
                    "the user name names " + userHost + ", but the connection is to " + hubHost);
        }
        if (user.length == 3 && !user[2].isEmpty() && !user[2].startsWith("?") && !user[2].startsWith("api-version")) {
            return Verdict.refuse(IotHubMqttConnect.NOT_AUTHORIZED,
                    "module identities are not served; connect as a device");
        }
        String deviceId = user[1];
        if (!deviceId.equals(connect.clientId())) {
            return Verdict.refuse(IotHubMqttConnect.IDENTIFIER_REJECTED,
                    "the client identifier must be the device ID '" + deviceId + "'");
        }
        Optional<IotHubRef> hub = arm.findByHost(hubHost);
        if (hub.isEmpty()) {
            return Verdict.refuse(IotHubMqttConnect.NOT_AUTHORIZED, "no hub has the host name " + hubHost);
        }
        Optional<IotHubBrokerManager.Broker> broker = brokers.broker(hub.get().name())
                .filter(running -> running.hub().incarnation() == hub.get().incarnation());
        if (broker.isEmpty()) {
            brokers.brokerUnavailable(hub.get());
            return Verdict.refuse(IotHubMqttConnect.SERVER_UNAVAILABLE,
                    "the hub's broker is not running (yet); see /health");
        }
        Optional<Device> device = devices.get(
                new IotHubDevices.Registry(hub.get().cloud(), hub.get().name(), hub.get().incarnation()), deviceId);
        if (device.isEmpty()) {
            return Verdict.refuse(IotHubMqttConnect.NOT_AUTHORIZED, "the hub has no device '" + deviceId + "'");
        }
        IotHubSas.DeviceCheck check = IotHubSas.checkDevice(connect.passwordText(), hubHost, device.get(), now);
        if (!check.accepted()) {
            return Verdict.refuse(IotHubMqttConnect.NOT_AUTHORIZED, check.refusal().orElseThrow());
        }
        return new Verdict(0, null, hub.get(), broker.get(), device.get(), check);
    }

    /**
     * The hub host name a client asked for in SNI, or null when it named none: a client that connects to
     * {@code localhost}, to floci-az's own name or to an IP address names no hub, and its user name picks one.
     */
    static String hostName(String sni) {
        if (sni == null) {
            return null;
        }
        String lower = sni.toLowerCase(Locale.ROOT);
        return HUB_SUFFIXES.stream().anyMatch(lower::endsWith) ? sni : null;
    }

    /**
     * The host name the client sent in SNI. Vert.x reports it only when it picks a certificate by name, and this
     * port has one certificate, so it is read from the TLS session.
     */
    private static String requestedServerName(NetSocket socket) {
        if (socket.indicatedServerName() != null) {
            return socket.indicatedServerName();
        }
        if (socket.sslSession() instanceof ExtendedSSLSession session) {
            for (SNIServerName name : session.getRequestedServerNames()) {
                if (name instanceof SNIHostName host) {
                    return host.getAsciiName();
                }
            }
        }
        return null;
    }

    /**
     * {@code text} as it is safe to log: a device chooses its client ID and user name, so control characters,
     * which could forge a log line, are replaced and the length is capped.
     */
    static String printable(String text) {
        if (text == null) {
            return null;
        }
        StringBuilder out = new StringBuilder(Math.min(text.length(), MAX_LOGGED_CHARS + 3));
        for (int i = 0; i < text.length() && out.length() < MAX_LOGGED_CHARS; i++) {
            char c = text.charAt(i);
            out.append(Character.isISOControl(c) ? '?' : c);
        }
        if (text.length() > MAX_LOGGED_CHARS) {
            out.append("...");
        }
        return out.toString();
    }

    /** One device connection, from its TLS handshake to its close. */
    private final class Connection {

        private final NetSocket device;
        private final String sni;
        private Buffer pending = Buffer.buffer();
        private long connectTimer;
        /** Set when the device hangs up before its connection is forwarded. */
        private boolean closedEarly;

        Connection(NetSocket device) {
            this.device = device;
            this.sni = hostName(requestedServerName(device));
        }

        void start() {
            connectTimer = vertx.setTimer(CONNECT_TIMEOUT_MS, id -> device.close());
            device.handler(this::read);
            device.exceptionHandler(e -> device.close());
            device.closeHandler(v -> {
                closedEarly = true;
                vertx.cancelTimer(connectTimer);
            });
        }

        private void read(Buffer chunk) {
            pending.appendBuffer(chunk);
            int available = pending.length();
            int length;
            try {
                // The fixed header is at most 5 bytes: only those are needed to know the packet's length.
                length = IotHubMqttConnect.packetLength(pending.getBytes(0, Math.min(5, available)),
                        Math.min(5, available));
            } catch (IotHubMqttConnect.MalformedException e) {
                LOG.debugv("IoT Hub MQTT: closed a connection to {0}: {1}", sni, e.getMessage());
                abort();
                return;
            }
            if (length > MAX_CONNECT_BYTES || (length < 0 && available > 5)) {
                LOG.debugv("IoT Hub MQTT: closed a connection to {0}: its CONNECT is over {1} bytes", sni,
                        String.valueOf(MAX_CONNECT_BYTES));
                abort();
                return;
            }
            if (length < 0 || length > available) {
                return;
            }
            device.pause();
            device.handler(null);
            vertx.cancelTimer(connectTimer);
            byte[] packet = pending.getBytes(0, length);
            Buffer rest = pending.getBuffer(length, available);
            pending = null;
            IotHubMqttConnect connect;
            try {
                connect = IotHubMqttConnect.parse(packet);
            } catch (IotHubMqttConnect.MalformedException e) {
                LOG.debugv("IoT Hub MQTT: closed a connection to {0}: {1}", sni, e.getMessage());
                abort();
                return;
            }
            vertx.executeBlocking(() -> check(sni, connect, Instant.now()), false).onComplete(result -> {
                if (result.failed()) {
                    LOG.warnv("IoT Hub MQTT: could not check a connection to {0}: {1}", sni,
                            result.cause().getMessage());
                    refuse(IotHubMqttConnect.SERVER_UNAVAILABLE);
                } else if (result.result().refusal() != 0) {
                    LOG.infov("IoT Hub MQTT: refused device ''{0}'' on {1} (CONNACK {2}): {3}",
                            printable(connect.clientId()), sni == null ? "(no SNI)" : sni,
                            result.result().refusal(), printable(result.result().reason()));
                    refuse(result.result().refusal());
                } else {
                    forward(connect, rest, result.result());
                }
            });
        }

        private void abort() {
            vertx.cancelTimer(connectTimer);
            device.close();
        }

        private void refuse(int code) {
            device.write(Buffer.buffer(IotHubMqttConnect.connack(code))).onComplete(done -> device.close());
        }

        private void forward(IotHubMqttConnect connect, Buffer rest, Verdict verdict) {
            EndpointInfo mqtt = verdict.broker().mqtt();
            client.connect(mqtt.port(), mqtt.host()).onComplete(connected -> {
                if (closedEarly) {
                    if (connected.succeeded()) {
                        connected.result().close();
                    }
                    return;
                }
                if (connected.failed()) {
                    LOG.warnv("IoT Hub MQTT: could not reach the broker of hub {0}: {1}", verdict.hub().name(),
                            connected.cause().getMessage());
                    brokers.brokerUnavailable(verdict.hub());
                    refuse(IotHubMqttConnect.SERVER_UNAVAILABLE);
                    return;
                }
                NetSocket broker = connected.result();
                boolean primary = verdict.check().key() == IotHubSas.DeviceKey.PRIMARY;
                IotHubMqttSessions.Session session = new IotHubMqttSessions.Session(verdict.hub(),
                        verdict.device().deviceId(), verdict.device().generationId(), primary,
                        primary ? verdict.device().primaryKey() : verdict.device().secondaryKey(),
                        device::close);
                // A Vert.x timer takes a long of milliseconds: a far-off se is capped rather than overflowed.
                long expiresAt = Math.min(verdict.check().expiresAt(), Long.MAX_VALUE / 1000 / 2);
                long expiresInMs = Math.max(1, expiresAt * 1000 - System.currentTimeMillis());
                long expiryTimer = vertx.setTimer(expiresInMs, id -> {
                    LOG.infov("IoT hub {0}: device {1}''s token expired; its MQTT session ends",
                            verdict.hub().name(), verdict.device().deviceId());
                    device.close();
                });
                device.closeHandler(v -> {
                    vertx.cancelTimer(expiryTimer);
                    sessions.closed(session);
                    broker.close();
                });
                broker.closeHandler(v -> device.close());
                broker.exceptionHandler(e -> broker.close());
                device.exceptionHandler(e -> device.close());

                broker.write(Buffer.buffer(connect.forBroker(verdict.broker().secret())));
                if (rest.length() > 0) {
                    broker.write(rest);
                }
                sessions.open(session);
                // A registry write between the check and open() found no session to end: look again.
                IotHubRef hub = verdict.hub();
                vertx.executeBlocking(() -> devices.get(
                        new IotHubDevices.Registry(hub.cloud(), hub.name(), hub.incarnation()),
                        session.deviceId()), false)
                        .onSuccess(now -> sessions.deviceChanged(hub.name(), hub.incarnation(),
                                session.deviceId(), now));
                device.pipeTo(broker);
                broker.pipeTo(device);
                LOG.infov("IoT hub {0}: device {1} connected over MQTT", verdict.hub().name(),
                        verdict.device().deviceId());
            });
        }
    }
}
