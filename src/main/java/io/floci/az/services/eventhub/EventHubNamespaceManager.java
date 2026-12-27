package io.floci.az.services.eventhub;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.docker.ArtemisJavaArgs;
import io.floci.az.core.docker.ContainerBuilder;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.core.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.az.core.docker.ContainerSpec;
import io.floci.az.core.docker.ContainerStorageHelper;
import io.floci.az.services.eventhub.ArtemisConfigGenerator.EntitySpec;
import io.floci.az.services.eventhub.ArtemisManagement.Call;
import io.floci.az.services.eventhub.HubTopology.Divert;
import io.floci.az.services.eventhub.HubTopology.Queue;
import io.floci.az.services.servicebus.ArtemisManagementAccess;
import io.floci.az.services.servicebus.ArtemisPatchVersions;
import io.floci.az.services.servicebus.ArtemisReadinessProbe;
import io.floci.az.services.servicebus.ServiceBusCbsResponder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Manages one Artemis container per Event Hubs namespace.
 * Each namespace gets its own isolated AMQP broker, analogous to how each RDS instance
 * gets its own PostgreSQL container in the AWS emulator.
 */
@ApplicationScoped
public class EventHubNamespaceManager {

    private static final Logger LOG = Logger.getLogger(EventHubNamespaceManager.class);

    /** The broker's own MBean, named after the {@code name} broker.xml gives it. */
    private static final String BROKER_MBEAN =
            "org.apache.activemq.artemis:broker=\"" + ArtemisConfigGenerator.BROKER_NAME + "\"";
    private static final String PARTITIONS_MBEAN = "io.floci.az.artemis:type=EventHubPartitions";
    private static final String RETENTION_MBEAN = "io.floci.az.artemis:type=EventHubRetention";

    /** Container-internal ports — always the same inside every Artemis container. */
    private static final int AMQP_PORT = 5672;
    private static final int AMQPS_PORT = 5671;
    private static final int READINESS_TIMEOUT_SECONDS = 60;
    private static final int JOLOKIA_PORT = 8161;

    /**
     * Immutable snapshot of a running namespace.
     *
     * @param containerId  Docker container ID (null when mocked)
     * @param amqpHost     host floci-az reaches the broker's AMQP and AMQPS ports at: localhost on the
     *                     host, the container IP when floci-az runs in a container (also in published
     *                     mode with a local Docker socket), the Docker daemon's host in published mode
     *                     otherwise (null when mocked)
     * @param clientHost   host reported to clients for those ports: the Docker daemon's host in
     *                     published mode, otherwise localhost. Never the container IP, which the
     *                     broker certificate does not name (null when mocked)
     * @param amqpPort     port plain AMQP is reached on at {@code amqpHost}: the published host
     *                     port, or the container port when floci-az runs in a container (0 when
     *                     mocked)
     * @param amqpsPort    the same for TLS AMQP (0 when mocked)
     * @param amqpHostPort host port Docker published plain AMQP on, whatever the endpoint mode;
     *                     the port that pairs with {@code clientHost} (0 when mocked)
     * @param amqpsHostPort host port Docker published TLS AMQP on (0 when mocked)
     * @param tlsCertPem   PEM-encoded self-signed cert for TLS AMQP (empty when mocked)
     * @param mocked       true when no real Artemis broker is backing this namespace
     */
    public record NamespaceState(String containerId, String amqpHost, String clientHost,
                                 int amqpPort, int amqpsPort, int amqpHostPort, int amqpsHostPort,
                                 String tlsCertPem, boolean mocked) {}

    // Artemis library patches, shared with the Service Bus broker — see where they are
    // copied in below for why each is needed.
    static final String PROTON_PATCH_RESOURCE = ArtemisPatchVersions.PROTON_PATCH_RESOURCE;
    static final String ARTEMIS_AMQP_PATCH_RESOURCE = ArtemisPatchVersions.ARTEMIS_AMQP_PATCH_RESOURCE;
    private static final String PROTON_J_PATH = ArtemisPatchVersions.PROTON_J_CONTAINER_PATH;
    private static final String ARTEMIS_AMQP_PATH = ArtemisPatchVersions.ARTEMIS_AMQP_CONTAINER_PATH;
    static final String ARTEMIS_EXTENSION_RESOURCE = "/artemis/servicebus-artemis-extension.jar";
    private static final String ARTEMIS_EXTENSION_PATH =
            "/var/lib/artemis-instance/lib/floci-az-artemis-extension.jar";

    private final ConcurrentHashMap<String, NamespaceState> namespaces = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ServiceBusCbsResponder> cbsResponders = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, EventHubManagementResponder> managementResponders =
            new ConcurrentHashMap<>();

    /** The brokers that run, by namespace; a mocked namespace has none. */
    private final ConcurrentHashMap<String, RunningBroker> runningBrokers = new ConcurrentHashMap<>();

    /**
     * A broker whose hubs can change.
     *
     * @param management where its Jolokia endpoint answers
     * @param configured the hubs its configuration names, which are on it unless one of the same name replaces them
     * @param hubs       the hubs it holds now, which the management responder reads too
     */
    private record RunningBroker(ArtemisManagement management, Map<String, EntitySpec> configured,
                                 Map<String, EntitySpec> hubs) {
    }

    private final EmulatorConfig config;
    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ArtemisConfigGenerator configGenerator;
    private final ArtemisTlsGenerator tlsGenerator;

    @Inject
    public EventHubNamespaceManager(EmulatorConfig config,
                                     ContainerBuilder containerBuilder,
                                     ContainerLifecycleManager lifecycleManager,
                                     ArtemisConfigGenerator configGenerator,
                                     ArtemisTlsGenerator tlsGenerator) {
        this.config = config;
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.configGenerator = configGenerator;
        this.tlsGenerator = tlsGenerator;
    }

    /** Starts a namespace that holds only the hubs its configuration names. */
    public NamespaceState startNamespace(String namespaceName, Map<String, EntitySpec> configured,
                                         int amqpHostPort, int amqpsHostPort) {
        return startNamespace(namespaceName, configured, Map.of(), amqpHostPort, amqpsHostPort);
    }

    /**
     * Starts an Artemis container for the given namespace and registers it.
     * Host ports of {@code 0} mean "allocate dynamically".
     *
     * @param configured the hubs its configuration names
     * @param created    the hubs created through ARM, each in place of a configured one of the same name
     */
    public synchronized NamespaceState startNamespace(String namespaceName, Map<String, EntitySpec> configured,
                                                      Map<String, EntitySpec> created,
                                                      int amqpHostPort, int amqpsHostPort) {
        // Synchronized, and re-checking inside the lock, as the Service Bus manager does:
        // the handler's own existence check is not atomic with this call, so two
        // overlapping creates would otherwise each start a broker and a responder, and
        // the second registration would orphan the first — leaking a daemon thread and
        // its Proton reactor's file descriptors.
        NamespaceState existing = namespaces.get(namespaceName);
        if (existing != null) {
            return existing;
        }
        String containerName = containerName(namespaceName);
        Map<String, EntitySpec> entities = withCreated(configured, created);

        LOG.infov("Starting Artemis broker for Event Hubs namespace ''{0}'' (plain:{1}, TLS:{2})",
                namespaceName, amqpHostPort == 0 ? "dynamic" : amqpHostPort,
                amqpsHostPort == 0 ? "dynamic" : amqpsHostPort);

        ArtemisTlsGenerator.TlsBundle tls;
        try {
            tls = tlsGenerator.generate(tlsHosts(containerName));
        } catch (Exception e) {
            throw new RuntimeException(
                    "Failed to generate TLS certificate for namespace: " + namespaceName, e);
        }

        String brokerXml = configGenerator.generate(namespaceName, entities, routedClientHosts());

        lifecycleManager.removeIfExists(containerName);

        ContainerBuilder.Builder broker = containerBuilder.newContainer(config.services().eventHub().artemisImage())
                .withName(containerName)
                .withLabels(ContainerStorageHelper.resourceIdentityLabels(
                        "eventhub", namespaceName, null, null, null))
                .withEnv("ANONYMOUS_LOGIN", "true")
                // broker.xml is replaced below, so disk tuning only delays AMQP readiness.
                .withEnv("EXTRA_ARGS", "--http-host 0.0.0.0 --relax-jolokia --no-autotune")
                .withPortBinding(AMQP_PORT, amqpHostPort)
                .withPortBinding(AMQPS_PORT, amqpsHostPort)
                .withDynamicPort(JOLOKIA_PORT)
                .withDockerNetwork(config.docker().network())
                .withLogRotation();
        config.services().eventHub().artemisHeap()
                .ifPresent(heap -> broker.withEnv("JAVA_ARGS", ArtemisJavaArgs.withHeap(heap)));
        ContainerSpec spec = broker.build();

        String containerId = lifecycleManager.create(spec);
        // One upload, not one per file: the instance directory is the image's volume, and Podman
        // hides a file under it from the second upload on (see copyFilesToContainer).
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("/var/lib/artemis-instance/etc-override/broker.xml",
                brokerXml.getBytes(StandardCharsets.UTF_8));
        files.put(ArtemisManagementAccess.CONTAINER_PATH,
                ArtemisManagementAccess.XML.getBytes(StandardCharsets.UTF_8));
        files.put("/var/lib/artemis-instance/etc-override/artemis.p12", tls.pkcs12Bytes());
        // The same two library patches the Service Bus broker gets. Artemis never
        // advertises max-message-size on ATTACH (spec-legal: unset means "no limit"),
        // but the Azure SDKs read the absent field as a zero-byte limit and reject
        // every send — so the patched proton-j sets it. The patched amqp-protocol
        // carries the MSSBCBS SASL mechanism the acceptors offer.
        files.put(PROTON_J_PATH, loadResource(PROTON_PATCH_RESOURCE));
        files.put(ARTEMIS_AMQP_PATH, loadResource(ARTEMIS_AMQP_PATCH_RESOURCE));
        // Carries EventHubPartitionPlugin, which stamps the partition each message belongs to;
        // the generated partition diverts filter on what it sets.
        files.put(ARTEMIS_EXTENSION_PATH, loadResource(ARTEMIS_EXTENSION_RESOURCE));
        lifecycleManager.copyFilesToContainer(containerId, files);

        ContainerLifecycleManager.ContainerInfo info = lifecycleManager.startCreated(containerId, spec);

        EndpointInfo amqpEndpoint = info.getEndpoint(AMQP_PORT);
        ArtemisReadinessProbe.awaitAmqp(amqpEndpoint, READINESS_TIMEOUT_SECONDS);
        EndpointInfo amqpsEndpoint = info.getEndpoint(AMQPS_PORT);
        ArtemisReadinessProbe.awaitAmqps(amqpsEndpoint, tls.certPem(), READINESS_TIMEOUT_SECONDS);

        // Answers the CBS put-token every Azure SDK sends before opening entity links;
        // the broker.xml divert routes those requests to the intercept queue this
        // attaches to. Same responder the Service Bus namespaces use.
        ServiceBusCbsResponder cbs = new ServiceBusCbsResponder(amqpEndpoint.host(), amqpEndpoint.port());
        cbs.start();
        cbsResponders.put(namespaceName, cbs);

        // Answers the $management READ every consumer issues before it can attach per partition.
        Map<String, EntitySpec> hubs = new ConcurrentHashMap<>(entities);
        EventHubManagementResponder management =
                new EventHubManagementResponder(amqpEndpoint.host(), amqpEndpoint.port(), hubs);
        management.start();
        managementResponders.put(namespaceName, management);

        // The topology the broker starts with is declared in broker.xml, written above and read as
        // the broker starts; Jolokia only changes it afterwards (applyHub). The two must agree on
        // every name, since a divert under another name over the same route delivers every message
        // twice, so both take it from ArtemisConfigGenerator.topology.
        registerBroker(namespaceName, new ArtemisManagement(info.getEndpoint(JOLOKIA_PORT)), configured, hubs);

        NamespaceState state = new NamespaceState(
                containerId, amqpEndpoint.host(), clientHost(),
                amqpEndpoint.port(), amqpsEndpoint.port(),
                // Every broker port is bound, so these are present; a 0 here would mean the
                // broker is not reachable from the host, not that it is on the container port.
                info.publishedHostPort(AMQP_PORT).orElse(0), info.publishedHostPort(AMQPS_PORT).orElse(0),
                tls.certPem(), false);
        namespaces.put(namespaceName, state);

        LOG.infov("Event Hubs namespace ''{0}'' ready: amqp:{1}, amqps:{2}",
                namespaceName, amqpEndpoint, amqpsEndpoint);
        return state;
    }

    /** Registers a mocked namespace with no backing broker — management API only. */
    public NamespaceState registerMockedNamespace(String namespaceName) {
        NamespaceState state = new NamespaceState(null, null, null, 0, 0, 0, 0, "", true);
        namespaces.put(namespaceName, state);
        LOG.infov("Registered mocked Event Hubs namespace ''{0}'' (no AMQP broker)", namespaceName);
        return state;
    }

    /**
     * Stops and removes the Artemis container for the given namespace.
     *
     * @return {@code true} if the namespace existed and was stopped; {@code false} if unknown
     */
    public synchronized boolean stopNamespace(String namespaceName) {
        // Shares startNamespace's lock: a delete arriving mid-start would otherwise see
        // no namespace, clean nothing up, and let the start it raced publish a namespace
        // the caller had already deleted — leaving its container and responder running.
        NamespaceState state = namespaces.remove(namespaceName);
        if (state == null) {
            return false;
        }
        runningBrokers.remove(namespaceName);
        ServiceBusCbsResponder cbs = cbsResponders.remove(namespaceName);
        if (cbs != null) {
            cbs.stop();
        }
        EventHubManagementResponder management = managementResponders.remove(namespaceName);
        if (management != null) {
            management.stop();
        }
        if (!state.mocked() && state.containerId() != null) {
            lifecycleManager.stopAndRemove(state.containerId(), null);
            LOG.infov("Stopped Artemis container for namespace ''{0}''", namespaceName);
        }
        return true;
    }

    /** Makes a broker known whose {@code hubs}, a map the caller shares with it, can change from here on. */
    void registerBroker(String namespaceName, ArtemisManagement management, Map<String, EntitySpec> configured,
                        Map<String, EntitySpec> hubs) {
        runningBrokers.put(namespaceName, new RunningBroker(management, Map.copyOf(configured), hubs));
    }

    /** The configured hubs with the created ones, which replace a configured one of the same name in any casing. */
    static Map<String, EntitySpec> withCreated(Map<String, EntitySpec> configured, Map<String, EntitySpec> created) {
        Map<String, EntitySpec> hubs = new LinkedHashMap<>(configured);
        created.forEach((name, spec) -> {
            hubs.keySet().removeIf(name::equalsIgnoreCase);
            hubs.put(name, spec);
        });
        return hubs;
    }

    /**
     * Makes a hub of a running broker what {@code spec} says: creates it, changes it, or, when {@code spec} is null,
     * removes it. Only the objects that differ are touched, so the events and the receivers of the partitions and
     * consumer groups that stay are kept.
     *
     * <p>ARM reads hub names in any casing and the broker does not, so a hub the broker holds under another casing is
     * replaced by this one. A configured hub that was replaced comes back, without events, when the hub that replaced
     * it is removed. A mocked namespace has no broker, and nothing happens.
     *
     * @throws IllegalStateException if the broker is not running, refused a change or did not answer; the hub is then
     *                               put back as it was, as far as the broker takes that
     */
    public void applyHub(String namespaceName, String hub, EntitySpec spec) {
        RunningBroker broker = runningBrokers.get(namespaceName);
        if (broker == null) {
            NamespaceState state = namespaces.get(namespaceName);
            if (state != null && state.mocked()) {
                return;
            }
            throw new IllegalStateException("The broker is not running");
        }
        synchronized (broker) {
            String held = spelling(broker.hubs(), hub);
            if (spec == null) {
                removeHub(namespaceName, broker, held, spelling(broker.configured(), hub));
                return;
            }
            EntitySpec before = broker.hubs().get(hub);
            changeHub(namespaceName, broker, hub, before, spec);
            if (held != null && !held.equals(hub)) {
                try {
                    changeHub(namespaceName, broker, held, broker.hubs().get(held), null);
                } catch (RuntimeException e) {
                    putBack(namespaceName, broker, hub, spec, before, e);
                    throw e;
                }
            }
        }
    }

    /** Removes the hub {@code held}, null for none, and gives the broker the configured one it replaced, if any. */
    private void removeHub(String namespaceName, RunningBroker broker, String held, String configured) {
        EntitySpec before = held == null ? null : broker.hubs().get(held);
        if (held != null) {
            changeHub(namespaceName, broker, held, before, null);
        }
        if (configured != null) {
            try {
                changeHub(namespaceName, broker, configured, null, broker.configured().get(configured));
            } catch (RuntimeException e) {
                if (held != null) {
                    putBack(namespaceName, broker, held, null, before, e);
                }
                throw e;
            }
        }
    }

    /** The name in {@code hubs} that is {@code hub} in some casing, or null. */
    private static String spelling(Map<String, EntitySpec> hubs, String hub) {
        return hubs.containsKey(hub) ? hub
                : hubs.keySet().stream().filter(hub::equalsIgnoreCase).findFirst().orElse(null);
    }

    /** Turns a hub from {@code from} into {@code to}, or leaves it as it was when the broker does not take that. */
    private void changeHub(String namespaceName, RunningBroker broker, String hub, EntitySpec from, EntitySpec to) {
        if (Objects.equals(from, to)) {
            return;
        }
        try {
            execute(namespaceName, broker, hub, from, to);
        } catch (RuntimeException e) {
            try {
                execute(namespaceName, broker, hub, to, from);
            } catch (RuntimeException undo) {
                e.addSuppressed(undo);
            }
            throw e;
        }
        if (to == null) {
            broker.hubs().remove(hub);
        } else {
            broker.hubs().put(hub, to);
        }
    }

    /**
     * Runs the calls of a change. A hub that goes is forgotten in a request of its own, sent once every other call has
     * succeeded: that forgets its sequence numbers too, and the broker runs the rest of a request after a call in it
     * failed, so in one request the events of a queue that stayed would be followed by numbers from 0.
     */
    private void execute(String namespaceName, RunningBroker broker, String hub, EntitySpec from, EntitySpec to) {
        broker.management().execute(hubChange(namespaceName, hub, from, to));
        if (to == null) {
            broker.management().execute(
                    List.of(new Call(PARTITIONS_MBEAN, "remove(java.lang.String)", List.of(hub), null)));
        }
    }

    /** Undoes a change that was made, after {@code failure} in one that belongs with it. */
    private void putBack(String namespaceName, RunningBroker broker, String hub, EntitySpec from, EntitySpec to,
                         RuntimeException failure) {
        try {
            changeHub(namespaceName, broker, hub, from, to);
        } catch (RuntimeException undo) {
            failure.addSuppressed(undo);
        }
    }

    /**
     * The management calls that turn a hub from {@code from} into {@code to}, either null for a hub that is not there.
     * New queues and diverts come before the partition count that sends events to them, and the old ones go after it,
     * so an event is never given a partition that has no queue. The partition plugin still knows a hub that goes;
     * {@link #execute} has it forgotten afterwards.
     */
    List<Call> hubChange(String namespaceName, String hub, EntitySpec from, EntitySpec to) {
        HubTopology before = topology(namespaceName, hub, from);
        HubTopology after = topology(namespaceName, hub, to);
        HubTopology added = after.minus(before);
        HubTopology removed = before.minus(after);
        List<Call> calls = new ArrayList<>();

        for (String address : added.addresses()) {
            Queue queue = added.queuesAt(address).getFirst();
            calls.add(new Call(BROKER_MBEAN, "createAddress(java.lang.String,java.lang.String)",
                    List.of(address, queue.routingType()), ArtemisManagement.ALREADY_EXISTS));
        }
        for (Queue queue : added.queues()) {
            // The queue is created if it is not there already; the flag makes one that is no error.
            calls.add(new Call(BROKER_MBEAN, "createQueue(java.lang.String,boolean)",
                    List.of(ArtemisManagement.json(queueConfiguration(queue)), true), null));
        }
        if (to != null && !after.consumerGroupQueues().isEmpty()) {
            calls.add(new Call(RETENTION_MBEAN, "configure(java.lang.String)",
                    List.of(after.consumerGroupQueues().stream()
                            .map(queue -> ArtemisConfigGenerator.retentionSpec(queue, to))
                            .collect(Collectors.joining(","))), null));
        }
        for (Divert divert : added.diverts()) {
            calls.add(new Call(BROKER_MBEAN, "createDivert(java.lang.String,java.lang.String,java.lang.String,"
                    + "java.lang.String,boolean,java.lang.String,java.lang.String)",
                    Arrays.asList(divert.name(), divert.name(), divert.address(), divert.forwardingAddress(), true,
                            divert.filter(), null), null));
        }

        if (to != null) {
            calls.add(new Call(PARTITIONS_MBEAN, "configure(java.lang.String)",
                    List.of(ArtemisConfigGenerator.partitionSpec(hub, to)), null));
        }

        for (Divert divert : removed.diverts()) {
            calls.add(new Call(BROKER_MBEAN, "destroyDivert(java.lang.String)", List.of(divert.name()),
                    ArtemisManagement.NOT_FOUND));
        }
        if (!removed.consumerGroupQueues().isEmpty()) {
            calls.add(new Call(RETENTION_MBEAN, "remove(java.lang.String)",
                    List.of(String.join(",", removed.consumerGroupQueues())), null));
        }
        for (Queue queue : removed.queues()) {
            calls.add(new Call(BROKER_MBEAN, "destroyQueue(java.lang.String,boolean,boolean)",
                    List.of(queue.name(), true, false), ArtemisManagement.NOT_FOUND));
        }
        List<String> kept = after.addresses();
        for (String address : removed.addresses()) {
            if (!kept.contains(address)) {
                calls.add(new Call(BROKER_MBEAN, "deleteAddress(java.lang.String,boolean)", List.of(address, true),
                        ArtemisManagement.NOT_FOUND));
            }
        }
        return calls;
    }

    private HubTopology topology(String namespaceName, String hub, EntitySpec spec) {
        return spec == null ? HubTopology.NONE
                : configGenerator.topology(namespaceName, hub, spec, routedClientHosts());
    }

    private static Map<String, Object> queueConfiguration(Queue queue) {
        Map<String, Object> configuration = new LinkedHashMap<>();
        configuration.put("name", queue.name());
        configuration.put("address", queue.address());
        configuration.put("routing-type", queue.routingType());
        configuration.put("durable", queue.durable());
        configuration.put("non-destructive", queue.consumerGroup());
        configuration.put("auto-delete", false);
        return configuration;
    }

    public Optional<NamespaceState> getNamespace(String namespaceName) {
        return Optional.ofNullable(namespaces.get(namespaceName));
    }

    public Map<String, NamespaceState> listNamespaces() {
        return Map.copyOf(namespaces);
    }

    /** Stops all running namespace containers. Called on application shutdown. */
    public void shutdownAll() {
        for (String ns : List.copyOf(namespaces.keySet())) {
            try {
                stopNamespace(ns);
            } catch (Exception e) {
                LOG.warnf(e, "Error stopping namespace '%s'", ns);
            }
        }
    }

    // ── Private helpers ──────────────────────────────────────────────────────

    /**
     * Hosts a TLS client may address the broker by besides localhost: its container name and, in
     * published endpoint mode, the Docker daemon's address, where its AMQPS port is published.
     */
    String[] tlsHosts(String containerName) {
        return lifecycleManager.publishedEndpoints()
                ? new String[]{containerName, lifecycleManager.daemonAddress()}
                : new String[]{containerName};
    }

    /**
     * Hosts besides localhost and the container name that a client may spell in a URI address:
     * the Docker daemon's host in published endpoint mode, where the broker's ports are published.
     * It stays in URL form, since it goes into an address that is a URI.
     */
    List<String> routedClientHosts() {
        return lifecycleManager.publishedEndpoints() ? List.of(lifecycleManager.daemonHost()) : List.of();
    }

    /**
     * The host clients are told to reach the broker at: the Docker daemon's host in published
     * endpoint mode, which {@link #tlsHosts} puts in the certificate, and localhost otherwise. Never
     * the host floci-az itself dials, which can be a container IP known only after the certificate
     * is generated.
     */
    String clientHost() {
        return lifecycleManager.publishedEndpoints() ? lifecycleManager.daemonHost() : "localhost";
    }

    String containerName(String namespaceName) {
        return ContainerStorageHelper.dockerName(config, "artemis-" + namespaceName);
    }

    private static byte[] loadResource(String resource) {
        try (InputStream stream =
                EventHubNamespaceManager.class.getResourceAsStream(resource)) {
            if (stream == null) {
                throw new IllegalStateException("Embedded Artemis resource not found: " + resource);
            }
            return stream.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read embedded Artemis resource: " + resource, e);
        }
    }
}
