package io.floci.az.services.postgres;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.cloud.CloudProfile;
import io.floci.az.core.cloud.CloudSuffix;
import io.floci.az.core.directory.AzureDirectory;
import io.floci.az.core.docker.ContainerBuilder;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.core.docker.ContainerSpec;
import io.floci.az.core.docker.ContainerStorageHelper;
import io.floci.az.core.docker.EphemeralPostgres;
import io.floci.az.core.tls.SidecarCertificates;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.PortAllocator;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages the Docker lifecycle of Azure Database for PostgreSQL (Flexible Server)
 * containers.
 *
 * <p>Each logical flexible server maps to one {@code postgres} (or configurable)
 * Docker container. Containers are started on-demand when the first create request
 * arrives, mirroring {@code SqlServerManager}.
 *
 * <p>Unlike Azure SQL there is <em>no EULA</em>: the {@code postgres} image is
 * PostgreSQL-licensed.
 *
 * <p>This class is intentionally free of SQL/DDL logic. Database creation and schema
 * migrations are the responsibility of the application (Flyway, Liquibase, EF Core,
 * etc.) — the emulator only manages container lifecycle and tracks resource metadata
 * in {@link PostgresState}.
 */
@ApplicationScoped
public class PostgresServerManager {

    private static final Logger LOG = Logger.getLogger(PostgresServerManager.class);
    /** The image's own databases: {@code POSTGRES_DB} and the two templates. Never created or dropped here. */
    private static final Set<String> ENGINE_DATABASES = Set.of("postgres", "template0", "template1");

    private static final int PG_CONTAINER_PORT = 5432;

    /** Below the 60 s exec wait, so a blocked ALTER ROLE is cancelled before the wait gives up. */
    private static final int ROTATION_STATEMENT_TIMEOUT_MS = 30_000;

    /** Where the certificate is copied to; the CA stays there for clients to fetch. */
    private static final String TLS_CERT_FILE = "/tls/server.crt";
    private static final String TLS_KEY_FILE = "/tls/server.key";
    private static final String TLS_CA_FILE = "/tls/ca.crt";
    private static final String TLS_INIT_FILE = "/docker-entrypoint-initdb.d/00-floci-az-tls.sh";

    /**
     * Turns TLS on as the image initializes the data directory. PostgreSQL refuses a private key that other users can
     * read, and the image's init scripts run as the server's own user, whose id differs between the Alpine and Debian
     * images. The file names are the defaults of {@code ssl_cert_file} and {@code ssl_key_file}.
     */
    private static final String TLS_INIT_SCRIPT = """
        install -m 644 %s "$PGDATA/server.crt"
        install -m 600 %s "$PGDATA/server.key"
        echo "ssl = on" >> "$PGDATA/postgresql.conf"
        """.formatted(TLS_CERT_FILE, TLS_KEY_FILE);

    @Inject EmulatorConfig config;
    @Inject ContainerLifecycleManager containerManager;
    @Inject ContainerBuilder containerBuilder;
    @Inject ContainerDetector containerDetector;
    @Inject PortAllocator portAllocator;
    @Inject SidecarCertificates certificates;
    @Inject AzureDirectory directory;

    /** containerId → container name, for cleanup on shutdown. */
    private final ConcurrentHashMap<String, String> managedContainers = new ConcurrentHashMap<>();

    /** containerId -> the fixed host port claimed for it, so the claim is released with the container. */
    private final ConcurrentHashMap<String, Integer> claimedPorts = new ConcurrentHashMap<>();

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Starts a PostgreSQL container for the given server entry and returns the updated
     * entry with {@code containerId} and {@code hostPort} populated.
     *
     * @throws RuntimeException if the container fails to start or become ready
     */
    public PostgresState.ServerEntry startServer(PostgresState.ServerEntry entry) {
        EmulatorConfig.PostgresServiceConfig pgConfig = config.services().postgres();
        String image = pgConfig.image();

        String containerName = containerName(entry.serverName());
        containerManager.removeIfExists(containerName);

        LOG.infof("Starting PostgreSQL container: server=%s image=%s", entry.serverName(), image);

        // Pull before claiming, not after: create() pulls the image, and a cold pull of a large

        // image would otherwise hold the port claimed but unbound for minutes, widening the

        // window for something else to take it. The call is idempotent and free once cached.

        containerManager.ensureImageAvailable(image);


        boolean tlsEnabled = pgConfig.tlsEnabled();
        Optional<String> azureHostName = tlsEnabled ? azureHostName(entry) : Optional.empty();
        SidecarCertificates.ServerCertificate tls = tlsEnabled ? certificates.issue(tlsHosts(azureHostName)) : null;

        int configuredPort = pgConfig.defaultPort();
        int requestedHostPort = portAllocator.allocateIfFree(configuredPort).orElse(0);
        if (configuredPort > 0 && requestedHostPort == 0) {
            LOG.warnf("Configured PostgreSQL default-port %d is already claimed or in use - falling back "
                + "to an OS-assigned host port for server=%s", configuredPort, entry.serverName());
        }

        ContainerSpec spec = EphemeralPostgres.apply(containerBuilder.newContainer(image)
            .withName(containerName)
            .withLabels(ContainerStorageHelper.resourceIdentityLabels("postgres", entry.serverName(),
                entry.subscriptionId(), entry.resourceGroupName(), entry.location()))
            .withPortBinding(PG_CONTAINER_PORT, requestedHostPort)   // 0 = OS picks (default-port unset or unavailable)
            .withDockerNetwork(config.docker().network())  // join the shared network when running in Docker
            .withNetworkAlias(azureHostName.orElse(null))
            .withEnv("POSTGRES_USER", entry.administratorLogin())
            .withEnv("POSTGRES_PASSWORD", entry.administratorLoginPassword())
            .withEnv("POSTGRES_DB", "postgres")
            .withLogRotation())   // no data volume: the container is removed before create and on stop
            .build();

        // Everything from here to the hand-off is inside the claim's ownership window: if it ends
        // in a throw, nothing has taken responsibility for the port yet, so the finally gives it
        // back. Guarding each individual step instead is what let this leak twice already.
        boolean claimTransferred = false;
        try {
            ContainerLifecycleManager.ContainerInfo info =
                tlsEnabled ? createWithTls(spec, tls) : containerManager.createAndStart(spec);
            String containerId = info.containerId();

            int hostPort = Optional.ofNullable(info.getEndpoint(PG_CONTAINER_PORT))
                .map(ContainerLifecycleManager.EndpointInfo::port)
                .orElseThrow(() -> new RuntimeException(
                    "Could not resolve host port for PostgreSQL container " + containerName));

            // Pick the address an application can actually reach (mirrors RedisCacheManager):
            // when floci-az runs inside a container, clients on the shared Docker network reach the
            // sidecar by its container name on the container port; otherwise via localhost:hostPort.
            String reachableHost;
            int reachablePort;
            if (containerManager.publishedEndpoints()) {
                reachableHost = containerManager.daemonAddress();
                // The published port: floci-az itself may reach the sidecar over the container network.
                reachablePort = info.publishedHostPort(PG_CONTAINER_PORT).orElse(hostPort);
            } else if (containerDetector.isRunningInContainer()) {
                reachableHost = azureHostName
                    .filter(host -> ContainerLifecycleManager.resolvesContainerNames(spec.networkMode()))
                    .orElse(containerName);
                reachablePort = PG_CONTAINER_PORT;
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
            LOG.infof("PostgreSQL container started: server=%s containerId=%s endpoint=%s:%d",
                entry.serverName(), containerId, reachableHost, reachablePort);

            try {
                // The reported host is the container name, which the default bridge does not resolve;
                // floci-az's own probe goes where it can connect.
                ContainerLifecycleManager.EndpointInfo probe =
                    containerDetector.isRunningInContainer() && !containerManager.connectsAtPublishedPorts()
                        ? ContainerLifecycleManager.containerNetworkEndpoint(spec, info, PG_CONTAINER_PORT)
                        : new ContainerLifecycleManager.EndpointInfo(reachableHost, reachablePort);
                waitForReady(probe.host(), probe.port(), probeUser(entry), pgConfig.startupTimeoutSeconds());
                if (tlsEnabled) {
                    removeStagedKey(entry.serverName(), containerId);
                }
            } catch (RuntimeException startupFailure) {
                // The caller rolls back state that never learned this containerId, so a failed
                // start must dispose of its own container or it leaks as a running orphan.
                managedContainers.remove(containerId);
                claimedPorts.remove(containerId);
                claimTransferred = false;
                try {
                    containerManager.stopAndRemove(containerId, null);
                } catch (Exception cleanup) {
                    LOG.warnf(cleanup, "Failed to clean up PostgreSQL container %s after start failure",
                        containerName);
                }
                throw startupFailure;
            }
            LOG.infof("PostgreSQL server ready: server=%s endpoint=%s:%d",
                entry.serverName(), reachableHost, reachablePort);

            return entry.withContainer(containerId, reachablePort, reachableHost);
        } finally {
            if (!claimTransferred) {
                releaseClaimedPort(requestedHostPort);
            }
        }
    }

    /** Creates the container and copies the certificate in before it starts, because the image reads it on first boot. */
    private ContainerLifecycleManager.ContainerInfo createWithTls(ContainerSpec spec,
                                                                  SidecarCertificates.ServerCertificate tls) {
        String containerId = containerManager.create(spec);
        try {
            containerManager.copyFilesToContainer(containerId, Map.of(
                TLS_CERT_FILE, tls.chainPem().getBytes(StandardCharsets.UTF_8),
                TLS_KEY_FILE, tls.privateKeyPem().getBytes(StandardCharsets.UTF_8),
                TLS_CA_FILE, tls.caPem().getBytes(StandardCharsets.UTF_8),
                TLS_INIT_FILE, TLS_INIT_SCRIPT.getBytes(StandardCharsets.UTF_8)));
            return containerManager.startCreated(containerId, spec);
        } catch (RuntimeException e) {
            try {
                containerManager.removeIfExists(containerId);
            } catch (RuntimeException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
    }

    /**
     * Deletes the key as it was copied in, which any user in the container can read and which can be the emulator's own
     * HTTPS key. The server uses the copy the init script made, readable by its own user only.
     */
    private void removeStagedKey(String serverName, String containerId) {
        ContainerLifecycleManager.ExecResult removed =
            containerManager.execInContainer(containerId, "rm", "-f", TLS_KEY_FILE);
        if (!removed.finished() || removed.exitCode() != 0) {
            LOG.warnf("Could not remove %s from the container of PostgreSQL server %s: %s", TLS_KEY_FILE, serverName,
                removed.output());
        }
    }

    private Optional<String> azureHostName(PostgresState.ServerEntry entry) {
        CloudProfile cloud = directory.cloudOfTenant(directory.tenantOfSubscription(entry.subscriptionId()));
        return ContainerStorageHelper.azureHostName(config, entry.serverName(), cloud, CloudSuffix.POSTGRES);
    }

    /**
     * The certificate names besides the loopback ones. The container name is not among them: the emulator CA may not
     * issue for it, and clients that enforce its name constraints reject a certificate with any name outside them.
     */
    private List<String> tlsHosts(Optional<String> azureHostName) {
        List<String> hosts = new ArrayList<>(azureHostName.stream().toList());
        if (containerManager.publishedEndpoints()) {
            hosts.add(containerManager.daemonAddress());
        }
        return hosts;
    }

    /**
     * Stops and removes the container associated with the given server entry.
     */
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

    public void stopServer(PostgresState.ServerEntry entry) {
        if (entry.containerId() == null) return;
        LOG.infof("Stopping PostgreSQL container: server=%s containerId=%s",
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
     * Changes the admin role's password inside the running container, as Azure does when an
     * update carries {@code administratorLoginPassword}. Connects over the container's local
     * socket as the admin role, authenticating with the current password through
     * {@code PGPASSWORD} rather than a flag. The new password travels only inside the
     * {@code ALTER ROLE} statement, and both passwords are redacted from the error raised on
     * failure, so neither ever reaches a log.
     *
     * <p>The statement carries a server-side timeout shorter than the exec wait, so one blocked
     * behind another transaction is cancelled and reported as an ordinary failure instead of
     * finishing after the caller gave up. If the exec still comes back without an exit code, the
     * statement may or may not have run: the outcome is then read from the server itself, by
     * logging in with the new password.
     *
     * @throws RuntimeException if the password was not changed, or if it cannot be told whether
     *                          it was; the caller keeps the old password in both cases
     */
    public void rotateAdminPassword(PostgresState.ServerEntry entry, String newPassword) {
        String login = entry.administratorLogin();
        String sql = "ALTER ROLE " + quoteIdentifier(login) + " WITH PASSWORD " + quoteLiteral(newPassword);
        runAsAdmin(entry, sql, login, newPassword, "Password rotation");
        LOG.infof("Rotated admin password for PostgreSQL server %s", entry.serverName());
    }

    /**
     * Adds the first password-based administrator to a server created with password sign-in off, as Azure
     * does the first time an update enables password authentication with an {@code administratorLogin}. The
     * generated superuser the server was created with stays, as Azure keeps a role once created; the new role is
     * a superuser too, so it can do everything the admin login of a password-created server can.
     *
     * @throws RuntimeException if the role was not created, or if it cannot be told whether it was; the caller
     *                          keeps the generated login in both cases
     */
    public void createAdminRole(PostgresState.ServerEntry entry, String login, String password) {
        // A retry after an attempt whose outcome was lost finds the role already there, so it sets the role up
        // again instead of failing on CREATE ROLE forever.
        String verb = roleExists(entry, login) ? "ALTER ROLE " : "CREATE ROLE ";
        String sql = verb + quoteIdentifier(login) + " WITH LOGIN SUPERUSER PASSWORD " + quoteLiteral(password);
        runAsAdmin(entry, sql, login, password, "Adding administrator login");
        LOG.infof("Added administrator login for PostgreSQL server %s", entry.serverName());
    }

    /**
     * Creates a database the ARM resource names, unless it exists already: a retry, a replay after a restart, or
     * one of the image's own. {@code CREATE DATABASE} has no {@code IF NOT EXISTS} and cannot run in a transaction,
     * so the lookup and the create are two statements.
     *
     * @throws RuntimeException if the database was not created, or if it cannot be told whether it was
     */
    public void createDatabase(PostgresState.ServerEntry entry, String name) {
        if (ENGINE_DATABASES.contains(name) || databaseExists(entry, name)) {
            return;
        }
        String action = "Creating database '" + name + "'";
        ContainerLifecycleManager.ExecResult result = runStatement(entry, "CREATE DATABASE " + quoteIdentifier(name));
        if (!result.finished()) {
            if (databaseExists(entry, name)) {
                return;
            }
            throw new RuntimeException(action + " timed out for PostgreSQL server '" + entry.serverName() + "'");
        }
        if (result.exitCode() != 0) {
            throw new RuntimeException(action + " failed for PostgreSQL server '" + entry.serverName() + "': "
                + redact(result.output(), entry.administratorLoginPassword()));
        }
        LOG.infof("Created database %s on PostgreSQL server %s", name, entry.serverName());
    }

    /**
     * Drops a database the ARM resource named, closing its open connections first ({@code WITH (FORCE)}, PostgreSQL
     * 13 and later), as Azure's delete does. The image's own databases are never dropped.
     *
     * @throws RuntimeException if the database is still there afterwards, or it cannot be told
     */
    public void dropDatabase(PostgresState.ServerEntry entry, String name) {
        if (ENGINE_DATABASES.contains(name)) {
            return;
        }
        ContainerLifecycleManager.ExecResult result =
            runStatement(entry, "DROP DATABASE IF EXISTS " + quoteIdentifier(name) + " WITH (FORCE)");
        if (result.finished() && result.exitCode() == 0) {
            LOG.infof("Dropped database %s on PostgreSQL server %s", name, entry.serverName());
            return;
        }
        if (!result.finished() && !databaseExists(entry, name)) {
            return;
        }
        throw new RuntimeException("Dropping database '" + name + "' failed for PostgreSQL server '"
            + entry.serverName() + "': " + redact(result.output(), entry.administratorLoginPassword()));
    }

    private boolean databaseExists(PostgresState.ServerEntry entry, String name) {
        ContainerLifecycleManager.ExecResult result = containerManager.execInContainer(
            entry.containerId(),
            List.of("PGPASSWORD=" + entry.administratorLoginPassword()),
            "psql", "-v", "ON_ERROR_STOP=1", "-U", entry.administratorLogin(), "-d", "postgres", "-tA", "-c",
            "SELECT 1 FROM pg_database WHERE datname = " + quoteLiteral(name));
        if (!result.finished() || result.exitCode() != 0) {
            throw new RuntimeException("Could not look up database '" + name + "' on PostgreSQL server '"
                + entry.serverName() + "': " + redact(result.output(), entry.administratorLoginPassword()));
        }
        return result.output() != null && result.output().strip().equals("1");
    }

    /** One statement as the server's admin role, outside a transaction, bounded by the server-side timeout. */
    private ContainerLifecycleManager.ExecResult runStatement(PostgresState.ServerEntry entry, String sql) {
        return containerManager.execInContainer(
            entry.containerId(),
            List.of("PGPASSWORD=" + entry.administratorLoginPassword(),
                "PGOPTIONS=-c statement_timeout=" + ROTATION_STATEMENT_TIMEOUT_MS),
            "psql", "-v", "ON_ERROR_STOP=1", "-U", entry.administratorLogin(), "-d", "postgres", "-c", sql);
    }

    private boolean roleExists(PostgresState.ServerEntry entry, String login) {
        ContainerLifecycleManager.ExecResult result = containerManager.execInContainer(
            entry.containerId(),
            List.of("PGPASSWORD=" + entry.administratorLoginPassword()),
            "psql", "-v", "ON_ERROR_STOP=1", "-U", entry.administratorLogin(), "-d", "postgres", "-tA", "-c",
            "SELECT 1 FROM pg_roles WHERE rolname = " + quoteLiteral(login));
        if (!result.finished() || result.exitCode() != 0) {
            throw new RuntimeException("Adding administrator login failed for PostgreSQL server '"
                + entry.serverName() + "': could not look up the role: "
                + redact(result.output(), entry.administratorLoginPassword()));
        }
        return result.output() != null && result.output().strip().equals("1");
    }

    /**
     * Runs one statement as the server's current admin role, bounded by a server-side timeout. {@code login} and
     * {@code password} are the credentials the statement sets, which settle an exec that never reports an exit
     * code, and are redacted from any error along with the current password.
     */
    private void runAsAdmin(PostgresState.ServerEntry entry, String sql, String login, String password,
                            String action) {
        ContainerLifecycleManager.ExecResult result = containerManager.execInContainer(
            entry.containerId(),
            List.of("PGPASSWORD=" + entry.administratorLoginPassword(),
                "PGOPTIONS=-c statement_timeout=" + ROTATION_STATEMENT_TIMEOUT_MS),
            "psql", "-v", "ON_ERROR_STOP=1", "-U", entry.administratorLogin(), "-d", "postgres", "-c", sql);
        if (!result.finished()) {
            confirmUnfinished(entry, login, password, action);
        } else if (result.exitCode() != 0) {
            throw new RuntimeException(action + " failed for PostgreSQL server '"
                + entry.serverName() + "': " + redact(result.output(), password, entry.administratorLoginPassword()));
        }
    }

    /**
     * Settles a statement whose exec never reported an exit code. Returns when the server accepts
     * {@code login} with {@code password}, and throws otherwise. The login goes over TCP on the container's own
     * address, because the image trusts socket and loopback connections whatever the password.
     * Only an explicit authentication failure counts as "not applied" (Postgres reports a missing role the same
     * way); anything else leaves the outcome unknown, and says so, since the caller is about to keep the old
     * credentials.
     */
    private void confirmUnfinished(PostgresState.ServerEntry entry, String login, String password, String action) {
        ContainerLifecycleManager.ExecResult probe = containerManager.execInContainer(
            entry.containerId(),
            List.of("PGPASSWORD=" + password, "PGUSER=" + login, "PGCONNECT_TIMEOUT=10"),
            "sh", "-c", "psql -h \"$(hostname -i | cut -d' ' -f1)\" -d postgres -tAc 'select 1'");
        if (probe.finished() && probe.exitCode() == 0) {
            return;
        }
        String output = redact(probe.output(), password, entry.administratorLoginPassword());
        if (probe.finished() && output.contains("password authentication failed")) {
            throw new RuntimeException(action + " timed out for PostgreSQL server '"
                + entry.serverName() + "' and was not applied");
        }
        throw new RuntimeException(action + " timed out for PostgreSQL server '" + entry.serverName()
            + "' and its outcome is unknown; send the update again to settle it: " + output);
    }

    static String quoteIdentifier(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    /** A standard SQL string literal; backslashes are literal since standard_conforming_strings is on by default. */
    static String quoteLiteral(String value) {
        return "'" + value.replace("'", "''") + "'";
    }

    private static String redact(String output, String... secrets) {
        String redacted = output == null ? "" : output.strip();
        for (String secret : secrets) {
            if (secret != null && !secret.isEmpty()) {
                redacted = redacted.replace(secret, "***");
            }
        }
        return redacted;
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    /** Protocol 3.0, the version every supported PostgreSQL speaks. */
    private static final int PROTOCOL_VERSION = 196_608;
    /** SQLSTATE cannot_connect_now: the postmaster is up but still starting, recovering or shutting down. */
    private static final String CANNOT_CONNECT_NOW = "57P03";
    private static final long READY_POLL_MILLIS = 500;
    private static final int READY_READ_TIMEOUT_MILLIS = 2_000;

    /** The role the readiness handshake names: the server's admin, or the image's default for an Entra-only server. */
    private static String probeUser(PostgresState.ServerEntry entry) {
        String login = entry.administratorLogin();
        return login == null || login.isBlank() ? "postgres" : login;
    }

    /**
     * Polls until PostgreSQL answers a startup message the way a server accepting sessions does, as
     * {@code pg_isready} decides it: an authentication request, or any error other than
     * {@code cannot_connect_now}.
     *
     * <p>A bare TCP connect is not proof: Docker's port proxy accepts before anything listens, and the
     * {@code postgres} image's first-boot init runs a temporary server that listens on no TCP address, then
     * restarts. The handshake needs no driver on the runtime classpath, and the connection is closed at the
     * authentication request, so no session is opened.
     *
     * <p>Throws when no such answer arrives before the deadline, so the caller fails the create (state
     * rollback, 500) instead of reporting a server nothing could reach as Ready.
     */
    static void waitForReady(String host, int port, String user, int timeoutSeconds) {
        LOG.infof("Waiting for PostgreSQL to be ready on %s:%d (timeout=%ds)…", host, port, timeoutSeconds);
        long deadline = System.currentTimeMillis() + (long) timeoutSeconds * 1000;
        boolean connected = false;
        while (System.currentTimeMillis() < deadline) {
            try (Socket s = new Socket(host, port)) {
                connected = true;
                s.setSoTimeout((int) Math.max(1, Math.min(READY_READ_TIMEOUT_MILLIS,
                    deadline - System.currentTimeMillis())));
                if (acceptsSessions(s, user)) {
                    LOG.infof("PostgreSQL ready: %s:%d", host, port);
                    return;
                }
            } catch (IOException e) {
                LOG.debugf("PostgreSQL on %s:%d not ready yet: %s", host, port, e.getMessage());
            }
            sleep(Math.max(0, Math.min(READY_POLL_MILLIS, deadline - System.currentTimeMillis())));
        }
        throw new RuntimeException(connected
            ? String.format("PostgreSQL on %s:%d did not accept sessions within %ds", host, port, timeoutSeconds)
            : String.format("PostgreSQL on %s:%d did not accept a connection within %ds", host, port, timeoutSeconds));
    }

    /**
     * Sends a protocol 3.0 startup message and reads the server's first reply: {@code 'R'} (an authentication
     * request) means it accepts sessions, an {@code 'E'} error means so too unless its SQLSTATE is
     * {@code cannot_connect_now}, and a closed connection means nothing is serving the port yet.
     */
    static boolean acceptsSessions(Socket socket, String user) throws IOException {
        ByteArrayOutputStream params = new ByteArrayOutputStream();
        for (String part : List.of("user", user, "database", "postgres")) {
            params.write(part.getBytes(StandardCharsets.UTF_8));
            params.write(0);
        }
        params.write(0);
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        out.writeInt(8 + params.size());
        out.writeInt(PROTOCOL_VERSION);
        params.writeTo(out);
        out.flush();

        DataInputStream in = new DataInputStream(socket.getInputStream());
        int type = in.read();
        if (type == 'R') {
            return true;
        }
        if (type != 'E') {
            return false;
        }
        byte[] body = new byte[Math.max(0, in.readInt() - 4)];
        in.readFully(body);
        return !CANNOT_CONNECT_NOW.equals(sqlState(body));
    }

    /** The {@code C} (SQLSTATE) field of an ErrorResponse body, or null when it carries none. */
    private static String sqlState(byte[] body) {
        int i = 0;
        while (i < body.length && body[i] != 0) {
            byte field = body[i++];
            int end = i;
            while (end < body.length && body[end] != 0) {
                end++;
            }
            if (field == 'C') {
                return new String(body, i, end - i, StandardCharsets.UTF_8);
            }
            i = end + 1;
        }
        return null;
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while waiting for PostgreSQL", ie);
        }
    }

    private String containerName(String serverName) {
        return ContainerStorageHelper.dockerName(config, "pg-" + serverName.toLowerCase().replaceAll("[^a-z0-9-]", "-"));
    }

    @PreDestroy
    void shutdown() {
        for (Map.Entry<String, String> e : managedContainers.entrySet()) {
            try {
                LOG.infof("Stopping PostgreSQL container on shutdown: %s", e.getValue());
                containerManager.stopAndRemove(e.getKey(), null);
            } catch (Exception ex) {
                LOG.warnf(ex, "Error stopping PostgreSQL container %s", e.getValue());
            }
        }
        managedContainers.clear();
        claimedPorts.values().forEach(portAllocator::release);
        claimedPorts.clear();
    }
}
