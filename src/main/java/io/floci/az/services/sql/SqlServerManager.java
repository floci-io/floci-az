package io.floci.az.services.sql;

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

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages the Docker lifecycle of Azure SQL Server containers.
 *
 * <p>Each logical server maps to one SQL Server container. Containers start on demand when the
 * first request arrives for a given server name, following the same pattern used by the Cosmos DB
 * engine providers.
 *
 * <p>The image only lets the {@code sa} password be set, so the server's administrator login is created
 * inside SQL Server once it accepts logins, and a password change is applied there too. The databases ARM
 * creates and deletes are created and dropped there as well. Those statements
 * run through the image's own {@code sqlcmd}, with every value passed as an environment scripting
 * variable so no secret reaches the exec's argv. There is no JDBC driver on the runtime classpath.
 */
@ApplicationScoped
public class SqlServerManager {

    private static final Logger LOG = Logger.getLogger(SqlServerManager.class);

    private static final int SQL_CONTAINER_PORT = 1433;
    private static final String SQLCMD = "/opt/mssql-tools18/bin/sqlcmd";
    /** Below the 60 seconds {@code ContainerLifecycleManager.execInContainer} waits for a command. */
    private static final String QUERY_TIMEOUT_SECONDS = "45";
    private static final String SA_LOGIN = "sa";
    /** What SQL Server logs before it exits when MSSQL_SA_PASSWORD breaks its password policy. */
    private static final String PASSWORD_POLICY_FAILURE = "Password validation failed";
    /** The policy line comes well before the container's last lines, so read a long tail. */
    private static final int STARTUP_LOG_TAIL = 300;
    private static final long PROBE_INTERVAL_MILLIS = 1_000L;
    /** How long a password change whose exec outlived its wait gets to land before it is reported unknown. */
    static final long UNSETTLED_CHANGE_WAIT_MILLIS = 30_000L;
    /** SQL Server's own databases, which an ARM database never creates or drops. */
    private static final Set<String> SYSTEM_DATABASES = Set.of("master", "tempdb", "model", "msdb");

    private final EmulatorConfig config;
    private final ContainerLifecycleManager containerManager;
    private final ContainerBuilder containerBuilder;
    private final ContainerDetector containerDetector;
    private final PortAllocator portAllocator;

    /** containerId → container name, for cleanup on shutdown. */
    private final ConcurrentHashMap<String, String> managedContainers = new ConcurrentHashMap<>();

    /** containerId -> the fixed host port claimed for it, so the claim is released with the container. */
    private final ConcurrentHashMap<String, Integer> claimedPorts = new ConcurrentHashMap<>();

    /**
     * containerId -> a password change whose outcome was reported unknown. Its exec was not stopped, so it can
     * land after the request gave up and leave {@code sa} on a password the server entry does not store.
     */
    private final ConcurrentHashMap<String, String> unsettledPasswords = new ConcurrentHashMap<>();

    /** {@link #UNSETTLED_CHANGE_WAIT_MILLIS}, shortened by tests. */
    long unsettledChangeWaitMillis = UNSETTLED_CHANGE_WAIT_MILLIS;

    @Inject
    public SqlServerManager(EmulatorConfig config,
                            ContainerLifecycleManager containerManager,
                            ContainerBuilder containerBuilder,
                            ContainerDetector containerDetector,
                            PortAllocator portAllocator) {
        this.config = config;
        this.containerManager = containerManager;
        this.containerBuilder = containerBuilder;
        this.containerDetector = containerDetector;
        this.portAllocator = portAllocator;
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Starts a SQL Server container for the given server entry and returns the
     * updated entry with {@code containerId} and {@code hostPort} populated.
     *
     * @throws IllegalStateException if the EULA has not been accepted
     * @throws RuntimeException      if the container fails to start or become ready
     */
    public SqlState.SqlServerEntry startServer(SqlState.SqlServerEntry entry) {
        requireEulaAccepted();

        EmulatorConfig.SqlServiceConfig sqlConfig = config.services().sql();
        String image = sqlConfig.image();
        String password = entry.administratorLoginPassword();

        String containerName = containerName(entry.serverName());
        containerManager.removeIfExists(containerName);

        LOG.infof("Starting SQL Server container: server=%s image=%s", entry.serverName(), image);

        // Pull before claiming, not after: create() pulls the image, and a cold pull of a large

        // image would otherwise hold the port claimed but unbound for minutes, widening the

        // window for something else to take it. The call is idempotent and free once cached.

        containerManager.ensureImageAvailable(image);


        int configuredPort = sqlConfig.defaultPort();
        int requestedHostPort = portAllocator.claimOrZero(configuredPort);
        if (configuredPort > 0 && requestedHostPort == 0) {
            LOG.warnf("Configured SQL Server default-port %d is already claimed or in use - falling back "
                + "to an OS-assigned host port for server=%s", configuredPort, entry.serverName());
        }

        ContainerSpec spec = containerBuilder.newContainer(image)
            .withName(containerName)
            .withLabels(ContainerStorageHelper.resourceIdentityLabels("sql", entry.serverName(),
                entry.subscriptionId(), entry.resourceGroupName(), entry.location()))
            .withPortBinding(SQL_CONTAINER_PORT, requestedHostPort)   // 0 = OS picks (default-port unset or unavailable)
            .withDockerNetwork(config.services().dockerNetwork())  // join the shared network when running in Docker
            .withEnv("ACCEPT_EULA", "Y")
            .withEnv("MSSQL_SA_PASSWORD", password)
            .withLogRotation()
            .build();

        // Everything from here to the hand-off is inside the claim's ownership window: if it ends
        // in a throw, nothing has taken responsibility for the port yet, so the finally gives it
        // back. Guarding each individual step instead is what let this leak twice already.
        boolean claimTransferred = false;
        try {
            ContainerLifecycleManager.ContainerInfo info = containerManager.createAndStart(spec);
            String containerId = info.containerId();

            int hostPort = Optional.ofNullable(info.getEndpoint(SQL_CONTAINER_PORT))
                .map(ContainerLifecycleManager.EndpointInfo::port)
                .orElseThrow(() -> new RuntimeException(
                    "Could not resolve host port for SQL Server container " + containerName));

            // Pick the address an application can actually reach (mirrors RedisCacheManager):
            // when floci-az runs inside a container, clients on the shared Docker network reach the
            // sidecar by its container name on the container port; otherwise via localhost:hostPort.
            String reachableHost;
            int reachablePort;
            if (containerManager.publishedEndpoints()) {
                reachableHost = containerManager.daemonAddress();
                // The published port: floci-az itself may reach the sidecar over the container network.
                reachablePort = info.publishedHostPort(SQL_CONTAINER_PORT).orElse(hostPort);
            } else if (containerDetector.isRunningInContainer()) {
                reachableHost = containerName;
                reachablePort = SQL_CONTAINER_PORT;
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
            LOG.infof("SQL Server container started: server=%s containerId=%s endpoint=%s:%d",
                entry.serverName(), containerId, reachableHost, reachablePort);

            try {
                // The reported host is the container name, which the default bridge does not resolve;
                // floci-az's own probe goes where it can connect.
                ContainerLifecycleManager.EndpointInfo probe =
                    containerDetector.isRunningInContainer() && !containerManager.connectsAtPublishedPorts()
                        ? ContainerLifecycleManager.containerNetworkEndpoint(spec, info, SQL_CONTAINER_PORT)
                        : new ContainerLifecycleManager.EndpointInfo(reachableHost, reachablePort);
                waitForReady(probe.host(), probe.port(), sqlConfig.startupTimeoutSeconds());
                awaitLogin(containerId, password, sqlConfig.startupTimeoutSeconds());
                createAdminLogin(containerId, entry.administratorLogin(), password);
            } catch (RuntimeException startupFailure) {
                managedContainers.remove(containerId);
                claimedPorts.remove(containerId);
                claimTransferred = false;
                try {
                    containerManager.stopAndRemove(containerId, null);
                } catch (RuntimeException cleanupFailure) {
                    startupFailure.addSuppressed(cleanupFailure);
                    LOG.warnf(cleanupFailure,
                        "Failed to remove unready SQL Server container '%s'", containerName);
                }
                throw startupFailure;
            }
            LOG.infof("SQL Server ready: server=%s endpoint=%s:%d", entry.serverName(), reachableHost, reachablePort);

            return entry.withContainer(containerId, reachablePort, reachableHost);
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

    /**
     * Applies a new administrator password inside the running server: the administrator login's and
     * {@code sa}'s, since the container authenticates every later statement as {@code sa} with the stored
     * password. Runs as {@code sa} with the old password.
     *
     * @throws SqlStartupException when SQL Server refuses the change; the stored password must then stay
     */
    public void rotateAdminPassword(SqlState.SqlServerEntry entry, String newPassword) {
        String login = entry.administratorLogin();
        String containerId = entry.containerId();
        String saPassword = currentSaPassword(entry);
        String sql = isSa(login)
            ? "ALTER LOGIN [sa] WITH PASSWORD = N'$(FLOCI_PWD)'"
            : "ALTER LOGIN [$(FLOCI_LOGIN)] WITH PASSWORD = N'$(FLOCI_PWD)'; "
                + "ALTER LOGIN [sa] WITH PASSWORD = N'$(FLOCI_PWD)'";
        ContainerLifecycleManager.ExecResult result = runAsSa(containerId, saPassword,
            Map.of("FLOCI_LOGIN", bracketed(login), "FLOCI_PWD", quoted(newPassword)), sql);
        if (!result.finished()) {
            // The exec outlived its wait but was not stopped, so the change may still land: wait for the new
            // password to work before reporting either way.
            if (awaitPassword(containerId, newPassword)) {
                unsettledPasswords.remove(containerId);
                return;
            }
            // Remembered so the next change can still log in as sa if this one lands after the request gives up.
            unsettledPasswords.put(containerId, newPassword);
            throw new SqlStartupException("ContainerStartFailed", "SQL Server did not finish changing the "
                + "administrator password in time, and its outcome is unknown; send the update again to settle it.");
        }
        if (result.exitCode() != 0 && loginSucceeds(containerId, newPassword)) {
            // The old password no longer logs in but the new one does: an earlier attempt landed after its request
            // gave up, and this retry settles it.
            unsettledPasswords.remove(containerId);
            return;
        }
        ensureSucceeded(result, "change the administrator password", newPassword, saPassword);
        unsettledPasswords.remove(containerId);
        LOG.infof("SQL Server administrator password changed: server=%s", entry.serverName());
    }

    /**
     * The password {@code sa} logs in with now: the stored one, unless an earlier change reported unknown has
     * since landed, in which case it is that change's password. Either way the next change applies to both logins.
     */
    private String currentSaPassword(SqlState.SqlServerEntry entry) {
        String stored = entry.administratorLoginPassword();
        String unsettled = unsettledPasswords.get(entry.containerId());
        if (unsettled == null || unsettled.equals(stored) || loginSucceeds(entry.containerId(), stored)) {
            return stored;
        }
        if (loginSucceeds(entry.containerId(), unsettled)) {
            LOG.infof("An earlier SQL Server administrator password change landed late: server=%s",
                entry.serverName());
            return unsettled;
        }
        return stored;
    }

    /**
     * Creates a database the ARM resource names, inside the running server, unless it exists already: a retry, or
     * the replay after a start. The system databases are never created or dropped here.
     *
     * @throws SqlStartupException when SQL Server refuses the statement
     */
    public void createDatabase(SqlState.SqlServerEntry entry, String name) {
        if (isSystemDatabase(name)) {
            return;
        }
        ensureSucceeded(runAsSa(entry.containerId(), currentSaPassword(entry), databaseVariables(name),
                "IF DB_ID(N'$(FLOCI_DB_NAME)') IS NULL CREATE DATABASE [$(FLOCI_DB)]"),
            "create database '" + name + "'", entry.administratorLoginPassword());
        LOG.infof("SQL database created: server=%s database=%s", entry.serverName(), name);
    }

    /**
     * Drops a database the ARM resource named, inside the running server. Open connections are rolled back first
     * ({@code SINGLE_USER WITH ROLLBACK IMMEDIATE}), as Azure's delete does not wait for clients to disconnect.
     *
     * @throws SqlStartupException when SQL Server refuses the statement
     */
    public void dropDatabase(SqlState.SqlServerEntry entry, String name) {
        if (isSystemDatabase(name)) {
            return;
        }
        ensureSucceeded(runAsSa(entry.containerId(), currentSaPassword(entry), databaseVariables(name),
                "IF DB_ID(N'$(FLOCI_DB_NAME)') IS NOT NULL BEGIN "
                    + "ALTER DATABASE [$(FLOCI_DB)] SET SINGLE_USER WITH ROLLBACK IMMEDIATE; "
                    + "DROP DATABASE [$(FLOCI_DB)]; END"),
            "drop database '" + name + "'", entry.administratorLoginPassword());
        LOG.infof("SQL database dropped: server=%s database=%s", entry.serverName(), name);
    }

    /** The name twice: escaped for {@code [...]} and for {@code N'...'}, since one variable cannot serve both. */
    private static Map<String, String> databaseVariables(String name) {
        return Map.of("FLOCI_DB", bracketed(name), "FLOCI_DB_NAME", quoted(name));
    }

    private static boolean isSystemDatabase(String name) {
        return SYSTEM_DATABASES.contains(name.toLowerCase());
    }

    public void stopServer(SqlState.SqlServerEntry entry) {
        if (entry.containerId() == null) return;
        LOG.infof("Stopping SQL Server container: server=%s containerId=%s",
            entry.serverName(), entry.containerId());
        // Give the port and the bookkeeping back first: stopAndRemove can throw on a daemon
        // hiccup, every caller swallows that, and the delete path has already dropped the
        // server from state, so nothing would ever retry the release.
        managedContainers.remove(entry.containerId());
        unsettledPasswords.remove(entry.containerId());
        Integer claimed = claimedPorts.remove(entry.containerId());
        if (claimed != null) {
            releaseClaimedPort(claimed);
        }
        containerManager.stopAndRemove(entry.containerId(), null);
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    void requireEulaAccepted() {
        String eula = config.services().sql().acceptEula();
        if (!"Y".equalsIgnoreCase(eula)) {
            throw new EulaNotAcceptedException(
                "You must set FLOCI_AZ_SERVICES_SQL_ACCEPT_EULA=Y to accept the "
                + "Microsoft SQL Server End-User License Agreement (EULA) before "
                + "using the Azure SQL Database service. "
                + "See: https://go.microsoft.com/fwlink/?linkid=857698");
        }
    }

    /**
     * Polls the SQL Server port until it accepts TCP connections. SQL Server opens its TDS port before it can
     * authenticate anyone, and before it has even applied the {@code sa} password, so this is only the first
     * step: {@link #awaitLogin} decides readiness.
     */
    static void waitForReady(String host, int port, int timeoutSeconds) {
        LOG.infof("Waiting for SQL Server to be ready on %s:%d (timeout=%ds)…", host, port, timeoutSeconds);
        long deadline = System.currentTimeMillis() + (long) timeoutSeconds * 1000;
        boolean tcpOpen = false;

        // Wait for the port to accept TCP connections
        while (System.currentTimeMillis() < deadline) {
            try (Socket socket = new Socket()) {
                long remainingMillis = deadline - System.currentTimeMillis();
                socket.connect(new InetSocketAddress(host, port),
                    Math.toIntExact(Math.min(1_000L, Math.max(1L, remainingMillis))));
                LOG.infof("SQL Server TCP %s:%d is open — waiting for engine init…", host, port);
                tcpOpen = true;
                break;
            } catch (Exception e) {
                long retryDelayMillis = Math.min(1_000L,
                    Math.max(0L, deadline - System.currentTimeMillis()));
                if (retryDelayMillis > 0) {
                    sleep(retryDelayMillis);
                }
            }
        }
        if (!tcpOpen) {
            throw new IllegalStateException(
                "SQL Server did not open TCP " + host + ":" + port
                    + " within " + timeoutSeconds + " seconds");
        }
    }

    /**
     * Waits until {@code sa} can log in, so a server is never reported ready before it can authenticate. A
     * container that exits first fails the start: with {@code PasswordNotComplex} when SQL Server refused the
     * password, which it does only after the port is already open.
     */
    void awaitLogin(String containerId, String saPassword, int timeoutSeconds) {
        long deadline = System.currentTimeMillis() + (long) timeoutSeconds * 1000;
        while (true) {
            Optional<ContainerLifecycleManager.ContainerStateInfo> containerState =
                containerManager.containerState(containerId);
            if (containerState.isPresent() && !containerState.get().isRunning()) {
                throw exitedBeforeReady(containerId, containerState.get().exitCode());
            }
            if (loginSucceeds(containerId, saPassword)) {
                return;
            }
            if (System.currentTimeMillis() >= deadline) {
                throw new IllegalStateException(
                    "SQL Server did not accept a login within " + timeoutSeconds + " seconds");
            }
            sleep(PROBE_INTERVAL_MILLIS);
        }
    }

    /** Whether {@code sa} logs in with {@code password} within {@link #unsettledChangeWaitMillis}. */
    private boolean awaitPassword(String containerId, String password) {
        long deadline = System.currentTimeMillis() + unsettledChangeWaitMillis;
        while (true) {
            if (loginSucceeds(containerId, password)) {
                return true;
            }
            if (System.currentTimeMillis() >= deadline) {
                return false;
            }
            sleep(PROBE_INTERVAL_MILLIS);
        }
    }

    private boolean loginSucceeds(String containerId, String saPassword) {
        try {
            ContainerLifecycleManager.ExecResult probe = runAsSa(containerId, saPassword, Map.of(), "SELECT 1");
            return probe.finished() && probe.exitCode() == 0;
        } catch (RuntimeException notYet) {
            // The exec itself failed (the container is stopping, or the daemon hiccupped): not ready yet; the
            // caller's next look at the container state says whether it exited.
            LOG.debugf("SQL Server login probe failed: %s", notYet.getMessage());
            return false;
        }
    }

    private SqlStartupException exitedBeforeReady(String containerId, Integer exitCode) {
        String log = containerManager.logs(containerId, STARTUP_LOG_TAIL, false);
        if (log.contains(PASSWORD_POLICY_FAILURE)) {
            return new SqlStartupException("PasswordNotComplex",
                "The provided password is not complex enough: SQL Server needs at least 8 characters, from at "
                    + "least three of uppercase letters, lowercase letters, digits and symbols.");
        }
        return new SqlStartupException("ContainerStartFailed",
            "The SQL Server container exited with code " + exitCode + " before it accepted a login.");
    }

    /** Creates the server's administrator login as a sysadmin, unless it is {@code sa}, which the image has. */
    void createAdminLogin(String containerId, String login, String password) {
        if (isSa(login)) {
            return;
        }
        ContainerLifecycleManager.ExecResult result = runAsSa(containerId, password,
            Map.of("FLOCI_LOGIN", bracketed(login), "FLOCI_PWD", quoted(password)),
            "CREATE LOGIN [$(FLOCI_LOGIN)] WITH PASSWORD = N'$(FLOCI_PWD)'; "
                + "ALTER SERVER ROLE sysadmin ADD MEMBER [$(FLOCI_LOGIN)]");
        ensureSucceeded(result, "create the administrator login", password);
    }

    /**
     * Runs one batch as {@code sa} through the image's sqlcmd. The password and every {@code $(NAME)} value
     * travel as environment entries of the exec, which sqlcmd reads as scripting variables, so neither reaches
     * the argv. Values must already be escaped for where they are used: see {@link #bracketed} and
     * {@link #quoted}. sqlcmd does not expand a variable inside a substituted value.
     */
    private ContainerLifecycleManager.ExecResult runAsSa(String containerId, String saPassword,
                                                         Map<String, String> variables, String sql) {
        List<String> env = new ArrayList<>();
        env.add("SQLCMDPASSWORD=" + saPassword);
        variables.forEach((name, value) -> env.add(name + "=" + value));
        // The query timeout ends a statement before execInContainer stops waiting for it: sqlcmd cancels it and
        // SQL Server rolls it back, so a batch reported unfinished or failed never completes later.
        return containerManager.execInContainer(containerId, env,
            SQLCMD, "-C", "-S", "localhost", "-U", SA_LOGIN, "-l", "5", "-t", QUERY_TIMEOUT_SECONDS, "-b", "-Q", sql);
    }

    private static void ensureSucceeded(ContainerLifecycleManager.ExecResult result, String action,
                                        String... secrets) {
        if (!result.finished()) {
            throw new SqlStartupException("ContainerStartFailed",
                "SQL Server did not finish to " + action + " in time.");
        }
        if (result.exitCode() != 0) {
            throw new SqlStartupException("ContainerStartFailed",
                "SQL Server could not " + action + ": " + redact(result.output(), secrets).strip());
        }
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

    /** A name for use inside {@code [...]}: a closing bracket is doubled. */
    static String bracketed(String name) {
        return name.replace("]", "]]");
    }

    /** A value for use inside {@code N'...'}: a single quote is doubled. */
    static String quoted(String value) {
        return value.replace("'", "''");
    }

    private static boolean isSa(String login) {
        return SA_LOGIN.equalsIgnoreCase(login);
    }

    /**
     * SQL Server's own password policy, the one MSSQL_SA_PASSWORD and CREATE LOGIN enforce: 8 to 128
     * characters, from at least three of uppercase letters, lowercase letters, digits and other characters.
     */
    static boolean meetsPasswordPolicy(String password) {
        if (password == null || password.length() < 8 || password.length() > 128) {
            return false;
        }
        int categories = 0;
        categories += password.chars().anyMatch(Character::isUpperCase) ? 1 : 0;
        categories += password.chars().anyMatch(Character::isLowerCase) ? 1 : 0;
        categories += password.chars().anyMatch(Character::isDigit) ? 1 : 0;
        categories += password.chars().anyMatch(c -> !Character.isLetterOrDigit(c)) ? 1 : 0;
        return categories >= 3;
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while waiting for SQL Server", ie);
        }
    }

    private String containerName(String serverName) {
        return ContainerStorageHelper.dockerName(config, "sql-" + serverName.toLowerCase().replaceAll("[^a-z0-9-]", "-"));
    }

    @PreDestroy
    void shutdown() {
        for (Map.Entry<String, String> e : managedContainers.entrySet()) {
            try {
                LOG.infof("Stopping SQL Server container on shutdown: %s", e.getValue());
                containerManager.stopAndRemove(e.getKey(), null);
            } catch (Exception ex) {
                LOG.warnf(ex, "Error stopping SQL container %s", e.getValue());
            }
        }
        managedContainers.clear();
        claimedPorts.values().forEach(portAllocator::release);
        claimedPorts.clear();
    }

    /** A server start or change SQL Server refused, with the ARM error code that names why. */
    public static class SqlStartupException extends RuntimeException {
        private final String code;

        public SqlStartupException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    /** Thrown when the SQL Server EULA has not been explicitly accepted. */
    public static class EulaNotAcceptedException extends RuntimeException {
        public EulaNotAcceptedException(String message) { super(message); }
    }
}
