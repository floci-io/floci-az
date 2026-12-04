package io.floci.az.services.mariadb;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.docker.ContainerBuilder;
import io.floci.az.core.docker.ContainerDetector;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.core.docker.ContainerSpec;
import io.floci.az.core.docker.ContainerStorageHelper;
import io.floci.az.core.docker.PortAllocator;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.Socket;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages the Docker lifecycle of Azure Database for MariaDB containers.
 *
 * <p>Each logical server maps to one MariaDB Docker container.
 * Mirrors {@link io.floci.az.services.mysql.MySqlServerManager}.
 */
@ApplicationScoped
public class MariaDbServerManager {

    private static final Logger LOG = Logger.getLogger(MariaDbServerManager.class);

    private static final int MARIADB_CONTAINER_PORT = 3306;

    /** Carries the rotation statement to the shell, so it never appears in an argv. */
    static final String ROTATION_SQL_ENV = "FLOCI_ROTATION_SQL";

    /** The engine's own schemas, which an ARM database never creates or drops. */
    private static final Set<String> ENGINE_DATABASES = Set.of("mysql", "information_schema", "performance_schema", "sys");

    @Inject EmulatorConfig config;
    @Inject ContainerLifecycleManager containerManager;
    @Inject ContainerBuilder containerBuilder;
    @Inject ContainerDetector containerDetector;
    @Inject PortAllocator portAllocator;

    private final ConcurrentHashMap<String, String> managedContainers = new ConcurrentHashMap<>();


    /** containerId -> the fixed host port claimed for it, so the claim is released with the container. */

    private final ConcurrentHashMap<String, Integer> claimedPorts = new ConcurrentHashMap<>();

    public MariaDbState.ServerEntry startServer(MariaDbState.ServerEntry entry) {
        EmulatorConfig.MariaDbServiceConfig mariaConfig = config.services().mariaDb();
        String image = mariaConfig.image();

        String containerName = containerName(entry.serverName());
        containerManager.removeIfExists(containerName);

        LOG.infof("Starting MariaDB container: server=%s image=%s", entry.serverName(), image);

        // Pull before claiming, not after: create() pulls the image, and a cold pull of a large

        // image would otherwise hold the port claimed but unbound for minutes, widening the

        // window for something else to take it. The call is idempotent and free once cached.

        containerManager.ensureImageAvailable(image);


        int configuredPort = mariaConfig.defaultPort();
        int requestedHostPort = portAllocator.claimOrZero(configuredPort);
        if (configuredPort > 0 && requestedHostPort == 0) {
            LOG.warnf("Configured MariaDB default-port %d is already claimed or in use - falling back "
                + "to an OS-assigned host port for server=%s", configuredPort, entry.serverName());
        }

        ContainerSpec spec = containerBuilder.newContainer(image)
            .withName(containerName)
            .withLabels(ContainerStorageHelper.resourceIdentityLabels("mariadb", entry.serverName(),
                entry.subscriptionId(), entry.resourceGroupName(), entry.location()))
            .withPortBinding(MARIADB_CONTAINER_PORT, requestedHostPort)   // 0 = OS picks (default-port unset or unavailable)
            .withDockerNetwork(config.services().dockerNetwork())
            .withEnv("MARIADB_ROOT_PASSWORD", entry.administratorLoginPassword())
            .withEnv("MARIADB_USER", entry.administratorLogin())
            .withEnv("MARIADB_PASSWORD", entry.administratorLoginPassword())
            .withEnv("MARIADB_DATABASE", "floci")
            .withLogRotation()
            .build();

        // Everything from here to the hand-off is inside the claim's ownership window: if it ends
        // in a throw, nothing has taken responsibility for the port yet, so the finally gives it
        // back. Guarding each individual step instead is what let this leak twice already.
        boolean claimTransferred = false;
        try {
            String containerId = containerManager.create(spec);
            try {
                containerManager.copyFileToContainer(containerId, grantAdminSql(entry.administratorLogin()),
                    "/docker-entrypoint-initdb.d/10-grant-admin.sql");
                ContainerLifecycleManager.ContainerInfo info = containerManager.startCreated(containerId, spec);

                int hostPort = Optional.ofNullable(info.getEndpoint(MARIADB_CONTAINER_PORT))
                    .map(ContainerLifecycleManager.EndpointInfo::port)
                    .orElseThrow(() -> new RuntimeException(
                        "Could not resolve host port for MariaDB container " + containerName));

                String reachableHost;
                int reachablePort;
                if (containerManager.publishedEndpoints()) {
                    reachableHost = containerManager.daemonAddress();
                    // The published port: floci-az itself may reach the sidecar over the container network.
                    reachablePort = info.publishedHostPort(MARIADB_CONTAINER_PORT).orElse(hostPort);
                } else if (containerDetector.isRunningInContainer()) {
                    reachableHost = containerName;
                    reachablePort = MARIADB_CONTAINER_PORT;
                } else {
                    reachableHost = "localhost";
                    reachablePort = hostPort;
                }

                managedContainers.put(containerId, containerName);

                // Record the port we claimed, not the one Docker reported: only a claimed port is
                // reserved in the allocator, and only that one may be released later.
                if (requestedHostPort > 0) {
                    claimedPorts.put(containerId, requestedHostPort);
                    claimTransferred = true;
                }
                LOG.infof("MariaDB container started: server=%s containerId=%s endpoint=%s:%d",
                    entry.serverName(), containerId, reachableHost, reachablePort);

                // The reported host is the container name, which the default bridge does not resolve;
                // floci-az's own probe goes where it can connect.
                ContainerLifecycleManager.EndpointInfo probe =
                    containerDetector.isRunningInContainer() && !containerManager.connectsAtPublishedPorts()
                        ? ContainerLifecycleManager.containerNetworkEndpoint(spec, info, MARIADB_CONTAINER_PORT)
                        : new ContainerLifecycleManager.EndpointInfo(reachableHost, reachablePort);
                waitForReady(probe.host(), probe.port(), mariaConfig.startupTimeoutSeconds());
                LOG.infof("MariaDB server ready: server=%s endpoint=%s:%d",
                    entry.serverName(), reachableHost, reachablePort);

                return entry.withContainer(containerId, reachablePort, reachableHost);
            } catch (RuntimeException e) {
                // The caller rolls back state that never learned this containerId, so a failed
                // start must dispose of its own container or it leaks as a running orphan.
                managedContainers.remove(containerId);
                claimedPorts.remove(containerId);
                claimTransferred = false;
                try {
                    containerManager.stopAndRemove(containerId, null);
                } catch (Exception cleanup) {
                    LOG.warnf(cleanup, "Failed to clean up MariaDB container %s after start failure",
                        containerName);
                }
                throw e;
            }
        } finally {
            if (!claimTransferred) {
                releaseClaimedPort(requestedHostPort);
            }
        }
    }

    /**

     * Gives a claimed fixed port back so a later create can have it again. Takes the port

     * rather than the containerId on purpose: a start that fails before the container is

     * registered has nothing in the map, and looking it up there would leak the claim.

     */

    private void releaseClaimedPort(int claimedPort) {

        if (claimedPort > 0) {

            portAllocator.release(claimedPort);

        }

    }

    public void stopServer(MariaDbState.ServerEntry entry) {
        if (entry.containerId() == null) return;
        LOG.infof("Stopping MariaDB container: server=%s containerId=%s",
            entry.serverName(), entry.containerId());
        // Give the port and the bookkeeping back first: stopAndRemove can throw on a daemon
        // hiccup, every caller swallows that, and the delete path has already dropped the
        // server from state, so nothing would ever retry the release.
        managedContainers.remove(entry.containerId());
        Integer claimed = claimedPorts.remove(entry.containerId());
        if (claimed != null) {
            releaseClaimedPort(claimed);
        }
        containerManager.stopAndRemove(entry.containerId(), null);
    }

    /**
     * The admin user created via MARIADB_USER only receives privileges on the init database,
     * but an Azure Database admin can create databases and manage grants. The image
     * entrypoint executes this on first init, before the server starts listening.
     */
    private static String grantAdminSql(String login) {
        String quoted = login.replace("'", "''");
        return "GRANT ALL PRIVILEGES ON *.* TO '" + quoted + "'@'%' WITH GRANT OPTION;\n"
             + "FLUSH PRIVILEGES;\n";
    }

    private void waitForReady(String host, int port, int timeoutSeconds) {
        LOG.infof("Waiting for MariaDB to be ready on %s:%d (timeout=%ds)…", host, port, timeoutSeconds);
        long deadline = System.currentTimeMillis() + (long) timeoutSeconds * 1000;

        while (System.currentTimeMillis() < deadline) {
            // The server speaks first in the MySQL/MariaDB protocol: a live server sends its
            // handshake packet immediately on accept. A bare TCP connect is not proof of
            // readiness — Docker's port proxy accepts connections long before the server
            // inside the container finishes first-time init and listens.
            try (Socket s = new Socket(host, port)) {
                s.setSoTimeout(2_000);
                if (s.getInputStream().read() != -1) {
                    LOG.infof("MariaDB ready: %s:%d", host, port);
                    return;
                }
            } catch (Exception e) {
                // not ready yet — retry until the deadline
            }
            sleep(1000);
        }

        // Callers surface this as a failed create (500 + state rollback) — a server that never
        // spoke the protocol must not be reported Ready.
        throw new RuntimeException(String.format(
            "MariaDB on %s:%d did not send a handshake within %ds", host, port, timeoutSeconds));
    }

    /**
     * Rotates the admin password inside the live container via ALTER USER, so credential
     * rotation through ARM keeps the data plane reachable. The root password is rotated in
     * the same batch: it starts equal to the create-time admin password, and keeping the two
     * in lockstep lets every future rotation authenticate with the state's current password.
     *
     * <p>Neither password reaches a command line, where any process in the container could
     * list it: the client authenticates with the current password through {@code MYSQL_PWD},
     * which the MariaDB client reads too, and the statement carrying the new one travels in the
     * exec's environment and reaches the client on stdin through the shell's {@code printf}
     * builtin. Both passwords are redacted from the error raised on failure.
     */
    public void rotateAdminPassword(MariaDbState.ServerEntry entry, String newPassword) {
        String sql = "ALTER USER '" + sqlQuote(entry.administratorLogin()) + "'@'%' IDENTIFIED BY '"
                + sqlQuote(newPassword) + "'; "
                + "ALTER USER 'root'@'localhost' IDENTIFIED BY '" + sqlQuote(newPassword) + "'; "
                + "FLUSH PRIVILEGES;";
        ContainerLifecycleManager.ExecResult result = containerManager.execInContainer(
            entry.containerId(),
            List.of("MYSQL_PWD=" + entry.administratorLoginPassword(), ROTATION_SQL_ENV + "=" + sql),
            "sh", "-c", "printf '%s\\n' \"$" + ROTATION_SQL_ENV + "\" | mariadb -uroot");
        if (result.exitCode() != 0) {
            throw new RuntimeException("Password rotation failed for MariaDB server '"
                + entry.serverName() + "': "
                + redact(result.output(), newPassword, entry.administratorLoginPassword()));
        }
        LOG.infof("Rotated admin password for MariaDB server %s", entry.serverName());
    }

    /**
     * Creates a database the ARM resource names, inside the live container, as Azure has it once the PUT completes.
     * {@code IF NOT EXISTS} makes a retry or a replay after a restart a no-op. The engine's own schemas are never
     * touched.
     *
     * @throws RuntimeException if MariaDB refuses the statement
     */
    public void createDatabase(MariaDbState.ServerEntry entry, String name) {
        if (ENGINE_DATABASES.contains(name.toLowerCase())) {
            return;
        }
        runAsRoot(entry, "CREATE DATABASE IF NOT EXISTS " + quoteIdentifier(name) + ";", "Creating database '" + name + "'");
        LOG.infof("Created database %s on MariaDB server %s", name, entry.serverName());
    }

    /**
     * Drops a database the ARM resource named, inside the live container. The engine's own schemas are never
     * dropped.
     *
     * @throws RuntimeException if MariaDB refuses the statement
     */
    public void dropDatabase(MariaDbState.ServerEntry entry, String name) {
        if (ENGINE_DATABASES.contains(name.toLowerCase())) {
            return;
        }
        runAsRoot(entry, "DROP DATABASE IF EXISTS " + quoteIdentifier(name) + ";", "Dropping database '" + name + "'");
        LOG.infof("Dropped database %s on MariaDB server %s", name, entry.serverName());
    }

    /**
     * Runs a batch as root, which shares the admin password. As in {@link #rotateAdminPassword}, the password
     * travels in {@code MYSQL_PWD} and the statement in the exec's environment, so neither reaches an argv.
     */
    private void runAsRoot(MariaDbState.ServerEntry entry, String sql, String action) {
        ContainerLifecycleManager.ExecResult result = containerManager.execInContainer(
            entry.containerId(),
            List.of("MYSQL_PWD=" + entry.administratorLoginPassword(), ROTATION_SQL_ENV + "=" + sql),
            "sh", "-c", "printf '%s\\n' \"$" + ROTATION_SQL_ENV + "\" | mariadb -uroot");
        if (!result.finished()) {
            throw new RuntimeException(action + " timed out for MariaDB server '" + entry.serverName() + "'");
        }
        if (result.exitCode() != 0) {
            throw new RuntimeException(action + " failed for MariaDB server '" + entry.serverName() + "': "
                + redact(result.output(), entry.administratorLoginPassword()));
        }
    }

    /** A backtick-quoted identifier; a backtick inside the name is doubled. */
    static String quoteIdentifier(String identifier) {
        return "`" + identifier.replace("`", "``") + "`";
    }

    private static String redact(String output, String... secrets) {
        String redacted = output == null ? "" : output;
        for (String secret : secrets) {
            if (secret != null && !secret.isEmpty()) {
                redacted = redacted.replace(secret, "***");
            }
        }
        return redacted;
    }

    private static String sqlQuote(String s) {
        return s.replace("\\", "\\\\").replace("'", "''");
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while waiting for MariaDB", ie);
        }
    }

    private String containerName(String serverName) {
        return ContainerStorageHelper.dockerName(config, "mariadb-" + serverName.toLowerCase().replaceAll("[^a-z0-9-]", "-"));
    }

    @PreDestroy
    void shutdown() {
        for (Map.Entry<String, String> e : managedContainers.entrySet()) {
            try {
                LOG.infof("Stopping MariaDB container on shutdown: %s", e.getValue());
                containerManager.stopAndRemove(e.getKey(), null);
            } catch (Exception ex) {
                LOG.warnf(ex, "Error stopping MariaDB container %s", e.getValue());
            }
        }
        managedContainers.clear();
        claimedPorts.values().forEach(portAllocator::release);
        claimedPorts.clear();
    }
}
